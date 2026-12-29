package com.nagalge.domain.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.repository.HandoverMaterialRepository;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.knowledge.service.GraphRebuildJobScheduler;
import com.nagalge.domain.knowledge.service.GraphRebuildJobWorker;
import com.nagalge.domain.knowledge.service.MaterialRoundService;
import com.nagalge.domain.knowledge.service.MaterialService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.Driver;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

// JOB-03 그래프 정리. 자료 삭제(API-023)가 아직 없어 정리 작업은 SQL로 넣는다
@SpringBootTest
class GraphRebuildJobIntegrationTest {
    private static final String NEO4J = "NEO4J_TEST_URI";
    private static final String QUESTION = "801";

    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired HandoverMaterialRepository handoverMaterialRepository;
    @Autowired MaterialService materialService;
    @Autowired MaterialRoundService materialRoundService;
    @Autowired GraphRebuildJobWorker graphRebuildJobWorker;
    @Autowired(required = false) GraphRebuildJobScheduler graphRebuildJobScheduler;
    @Autowired TransactionTemplate transactions;
    @Autowired Driver neo4j;
    @MockitoSpyBean GraphPersistenceService graphPersistenceService;

    private long company, otherCompany, handover, member;

    @BeforeEach
    void setup() {
        // 다른 테스트가 남긴 작업은 가져오지 않는다
        jdbc.update("update jobs set status = 'succeeded', finished_at = now()"
                + " where kind = 'graph_build' and finished_at is null");
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        otherCompany = Long.parseLong(companies.save(new Member.Company("다른 회사")).id());
        member = Long.parseLong(accounts.create("graph-" + UUID.randomUUID() + "@example.org", saved, "test").id());
        handover = handover(company);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id in (?, ?)", company, otherCompany);
        if (System.getenv(NEO4J) != null)
            neo4j.executableQuery("MATCH (node) WHERE node.companyId IN $companies DETACH DELETE node")
                    .withParameters(Map.of("companies", List.of(Long.toString(company), Long.toString(otherCompany))))
                    .execute();
    }

    // ---- 자료 한 건 정리 ----

    @Test
    @DisplayName("삭제한 자료만 지우고 같은 값의 다른 파일, 다른 건, 다른 회사, 승인 그래프는 남긴다")
    @EnabledIfEnvironmentVariable(named = NEO4J, matches = ".+")
    void removesOnlyDeletedMaterialAndRepeatsSafely() {
        long otherHandover = handover(company);
        long otherCompanyHandover = handover(otherCompany);
        saveFact(company, handover, 11, "7001", "1,200원");
        saveFact(company, handover, 12, "7002", "1,200원");
        saveFact(company, otherHandover, 11, "7001", "1,200원");
        saveFact(otherCompany, otherCompanyHandover, 11, "7001", "1,200원");
        // 같은 건 번호라도 회사가 다르면 남아야 한다
        saveFact(otherCompany, handover, 11, "7001", "1,200원");
        saveApprovedFact(11);
        long job = cleanupJob(11);

        assertTrue(graphRebuildJobWorker.runNext());

        assertEquals("succeeded/", job(job));
        assertRemainingGraph(otherHandover, otherCompanyHandover);

        // 같은 삭제 작업이 다시 들어와도 결과가 같다
        jdbc.update("update jobs set status = 'waiting', finished_at = null where id = ?", job);
        assertTrue(graphRebuildJobWorker.runNext());
        assertEquals("succeeded/", job(job));
        assertRemainingGraph(otherHandover, otherCompanyHandover);
    }

    @Test
    @DisplayName("그래프를 지운 직후 멈추면 같은 작업을 다시 실행해 성공으로 끝낸다")
    @EnabledIfEnvironmentVariable(named = NEO4J, matches = ".+")
    void repeatsJobWhenServerStopsRightAfterGraphDeletion() {
        saveFact(company, handover, 11, "7001", "1,200원");
        saveFact(company, handover, 12, "7002", "1,200원");
        long job = cleanupJob(11);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("server stopped");
        }).when(graphPersistenceService).deleteMaterialDrafts(any(), any());

        assertThrows(IllegalStateException.class, graphRebuildJobWorker::runNext);
        assertEquals("waiting/", job(job));
        assertEquals(List.of("12"), draftMaterials(company, handover));

        doCallRealMethod().when(graphPersistenceService).deleteMaterialDrafts(any(), any());
        assertTrue(graphRebuildJobWorker.runNext());
        assertEquals("succeeded/", job(job));
        assertEquals(List.of("12"), draftMaterials(company, handover));
    }

    // ---- 수집 마무리 확인 ----

    @Test
    @DisplayName("정리한 뒤 다시 들어온 삭제 자료도 마무리 때 지우고 건을 완료로 바꾼다")
    @EnabledIfEnvironmentVariable(named = NEO4J, matches = ".+")
    void finalCheckRemovesLateDraftBeforeCompleting() throws Exception {
        saveFact(company, handover, 12, "7002", "1,200원");
        cleanupJob(11);
        runAll();
        // 삭제할 때 이미 돌고 있던 자료 처리가 정리보다 늦게 저장했다
        saveFact(company, handover, 11, "7001", "1,200원");
        long rebuild = finishCollection(UUID.randomUUID());
        materialService.releaseReadyGraphRebuilds();

        assertNotNull(graphRebuildJobScheduler);
        graphRebuildJobScheduler.tick();
        for (int i = 0; i < 100 && !job(rebuild).equals("succeeded/"); i++) Thread.sleep(100);

        assertEquals("succeeded/", job(rebuild));
        assertEquals(List.of("12"), draftMaterials(company, handover));
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("파일 처리, 삭제 정리, 마무리 확인이 모두 성공해야 완료가 된다")
    void completesOnlyAfterFilesCleanupAndFinalCheck() {
        stubGraph(false);
        UUID round = UUID.randomUUID();
        long file = material("succeeded", null);
        cleanupJob(11);
        long processing = materialJob(file, round, "running");
        long rebuild = finishCollection(round);

        runAll();
        assertEquals("processing", caseStatus());
        materialService.releaseReadyGraphRebuilds();
        assertFalse(graphRebuildJobWorker.runNext());

        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where id = ?", processing);
        materialRoundService.settle(company, handover);
        assertEquals("processing", caseStatus());

        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuild));
        assertEquals("completed", caseStatus());
        verify(graphPersistenceService, times(2)).deleteMaterialDrafts(scope(company, handover), List.of("11"));
    }

    @Test
    @DisplayName("다른 파일로 바꾼 실패 파일은 마무리 작업을 막지 않는다")
    void replacedFailedFileDoesNotBlockFinalCheck() {
        stubGraph(false);
        UUID round = UUID.randomUUID();
        long failed = material("failed", null);
        cleanupJob(11);
        materialJob(failed, round, "failed");
        long rebuild = finishCollection(round);
        runAll();
        materialRoundService.settle(company, handover);
        assertEquals("failed", caseStatus());
        materialService.releaseReadyGraphRebuilds();
        assertFalse(graphRebuildJobWorker.runNext());

        material("succeeded", failed);
        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuild));
        assertEquals("completed", caseStatus());
    }

    // ---- 실패와 재시도 ----

    @Test
    @DisplayName("30초, 2분 뒤 재시도까지 실패하면 실패를 남기고 건을 완료로 바꾸지 않는다")
    void failsCaseAfterThreeAttempts() {
        doThrow(new ServiceUnavailableException("down")).when(graphPersistenceService)
                .deleteMaterialDrafts(any(), any());
        long cleanup = cleanupJob(11);
        long rebuild = finishCollection(UUID.randomUUID());

        for (int delay : List.of(30, 120)) {
            assertTrue(graphRebuildJobWorker.runNext());
            // 기다리는 동안에는 실패로 보이지 않는다
            assertEquals("waiting/", job(cleanup));
            assertEquals("processing", caseStatus());
            assertTrue(jdbc.queryForObject("select run_at between now() + ? * interval '1 second'"
                    + " and now() + ? * interval '1 second' from jobs where id = ?",
                    Boolean.class, delay - 10, delay, cleanup));
            assertFalse(graphRebuildJobWorker.runNext());
            jdbc.update("update jobs set run_at = now() where id = ?", cleanup);
        }
        assertTrue(graphRebuildJobWorker.runNext());

        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(cleanup));
        assertEquals("failed", caseStatus());
        materialService.releaseReadyGraphRebuilds();
        assertFalse(graphRebuildJobWorker.runNext());
        assertEquals("waiting/", job(rebuild));
        assertEquals("failed", caseStatus());
    }

    @Test
    @DisplayName("마무리 확인이 끝내 실패해도 건을 완료로 바꾸지 않는다")
    void failsCaseWhenFinalCheckFails() {
        stubGraph(false);
        cleanupJob(11);
        runAll();
        long rebuild = finishCollection(UUID.randomUUID());
        materialService.releaseReadyGraphRebuilds();
        // 지웠는데도 그래프에 삭제한 자료가 남아 있다
        stubGraph(true);
        for (int i = 0; i < 3; i++) {
            assertTrue(graphRebuildJobWorker.runNext());
            jdbc.update("update jobs set run_at = now() where id = ? and status = 'waiting'", rebuild);
        }
        assertEquals("failed/GRAPH_UPDATE_FAILED", job(rebuild));
        assertEquals("failed", caseStatus());
    }

    @Test
    @DisplayName("정리가 이미 실패한 뒤에 수집을 끝내도 처리 중에 멈추지 않고 실패가 된다")
    void settlesCaseWhenCleanupFailedBeforeFinishing() {
        long cleanup = cleanupJob(11);
        jdbc.update("update jobs set status = 'failed', finished_at = now(), error_code = 'GRAPH_STORE_UNAVAILABLE'"
                + " where id = ?", cleanup);
        finishCollection(UUID.randomUUID());
        assertFalse(graphRebuildJobWorker.runNext());
        assertEquals("processing", caseStatus());

        assertTrue(graphRebuildJobWorker.settleNextStalledHandover());
        assertEquals("failed", caseStatus());
        assertFalse(graphRebuildJobWorker.settleNextStalledHandover());
    }

    // ---- 도우미 ----

    private void stubGraph(boolean remaining) {
        doNothing().when(graphPersistenceService).deleteMaterialDrafts(any(), any());
        doReturn(remaining).when(graphPersistenceService).hasMaterialDrafts(eq(scope(company, handover)), any());
    }

    private void runAll() {
        while (graphRebuildJobWorker.runNext()) { }
    }

    private static Scope scope(long company, long handover) {
        return new Scope(Long.toString(company), Long.toString(handover));
    }

    private void saveFact(long company, long handover, long material, String chunk, String value) {
        var request = new GraphExtractionRequest(scope(company, handover), Long.toString(material),
                List.of(new Chunk(chunk, value, "2행")), List.of(new Question(QUESTION, "거래", "단가", true)));
        var response = new GraphExtractionResponse(
                List.of(new Fact(QUESTION, "단가", value, null, Map.of(), List.of(chunk))), List.of());
        assertEquals(1, graphPersistenceService.saveDraft(request, response,
                new MaterialSource(material + ".xlsx", null)).savedFactCount());
    }

    private void saveApprovedFact(long material) {
        neo4j.executableQuery("""
                CREATE (:ApprovedFact {companyId: $companyId, handoverId: $handoverId, graphRevision: 'r1',
                                       questionId: '801', materialId: $materialId})
                       -[:APPROVED_EVIDENCE]->
                       (:ApprovedSource {companyId: $companyId, handoverId: $handoverId, graphRevision: 'r1',
                                         kind: 'material', sourceId: '7001', materialId: $materialId})
                """).withParameters(Map.of("companyId", Long.toString(company),
                "handoverId", Long.toString(handover), "materialId", Long.toString(material))).execute();
    }

    private void assertRemainingGraph(long otherHandover, long otherCompanyHandover) {
        List<DraftFact> facts = graphPersistenceService.findDraft(scope(company, handover));
        assertEquals(List.of("1,200원"), facts.stream().map(DraftFact::value).toList());
        assertEquals(List.of("7002"), facts.getFirst().sources().stream().map(Source::chunkId).toList());
        assertEquals(List.of("12"), draftMaterials(company, handover));
        assertEquals(List.of("11"), draftMaterials(company, otherHandover));
        assertEquals(List.of("11"), draftMaterials(otherCompany, otherCompanyHandover));
        assertEquals(List.of("11"), draftMaterials(otherCompany, handover));
        assertEquals(1, neo4j.executableQuery("""
                MATCH (fact:ApprovedFact {companyId: $companyId})-[:APPROVED_EVIDENCE]->(:ApprovedSource)
                RETURN count(fact) AS approved
                """).withParameters(Map.of("companyId", Long.toString(company))).execute()
                .records().getFirst().get("approved").asInt());
    }

    // 답변과 출처 조각 어느 쪽에라도 남아 있는 자료
    private List<String> draftMaterials(long company, long handover) {
        return neo4j.executableQuery("""
                MATCH (node:DraftFact|Chunk {companyId: $companyId, handoverId: $handoverId})
                RETURN DISTINCT node.materialId AS material ORDER BY material
                """).withParameters(Map.of("companyId", Long.toString(company),
                "handoverId", Long.toString(handover))).execute()
                .records().stream().map(row -> row.get("material").asString()).toList();
    }

    private long handover(long company) {
        return insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'collecting') returning id
                """, company);
    }

    private long material(String status, Long replaces) {
        return insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format, size_bytes,
                                                content_hash, status, failure_code, added_by, replaces_material_id)
                values (?, ?, 'upload', 'a.pdf', 'pdf', 1, ?, ?, ?, ?, ?) returning id
                """, company, handover, UUID.randomUUID().toString().replace("-", "").repeat(2), status,
                status.equals("failed") ? "PARSE_FAILED" : null, member, replaces);
    }

    private long materialJob(long material, UUID round, String status) {
        return insert("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key,
                                  finished_at)
                values (?, ?, 'material_process', ?, 'material', ?, ?, ?, case when ? then now() end) returning id
                """, company, handover, status, material, round, "file/" + UUID.randomUUID(), status.equals("failed"));
    }

    private long cleanupJob(long material) {
        return insert("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key)
                values (?, ?, 'graph_build', 'waiting', 'material', ?, gen_random_uuid(), ?) returning id
                """, company, handover, material, "cleanup/" + UUID.randomUUID());
    }

    // 수집 끝내기(API-024)처럼 마무리 작업을 등록하고 처리 중으로 바꾼다
    private long finishCollection(UUID round) {
        transactions.executeWithoutResult(status -> {
            assertEquals(1, handoverMaterialRepository.enqueueGraphRebuild(company, handover, round));
            jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        });
        return jdbc.queryForObject("select id from jobs where handover_id = ? and kind = 'graph_build' and round_key = ?",
                Long.class, handover, round);
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String job(long id) {
        return jdbc.queryForObject("select concat(status, '/', error_code) from jobs where id = ?", String.class, id);
    }

    private String caseStatus() {
        return jdbc.queryForObject("select material_status from handovers where id = ?", String.class, handover);
    }
}
