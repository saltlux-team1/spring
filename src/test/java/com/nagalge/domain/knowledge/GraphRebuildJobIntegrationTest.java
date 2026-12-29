package com.nagalge.domain.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.knowledge.service.GraphRebuildJobScheduler;
import com.nagalge.domain.knowledge.service.GraphRebuildJobWorker;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.service.MaterialRoundService;
import com.nagalge.domain.material.service.MaterialService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.Driver;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

// JOB-03 그래프 정리. 자료 삭제(API-023)가 아직 없어 정리 작업은 SQL로 넣는다
@SpringBootTest
@AutoConfigureMockMvc
class GraphRebuildJobIntegrationTest {
    private static final String NEO4J = "NEO4J_TEST_URI";
    private static final String QUESTION = "801";

    @Autowired MockMvc mvc;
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
    private Cookie writer;

    @BeforeEach
    void setup() throws Exception {
        // 다른 테스트가 남긴 작업은 가져오지 않는다
        jdbc.update("update jobs set status = 'succeeded', finished_at = now()"
                + " where kind = 'graph_build' and finished_at is null");
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        otherCompany = Long.parseLong(companies.save(new Member.Company("다른 회사")).id());
        String email = "graph-" + UUID.randomUUID() + "@example.org";
        member = Long.parseLong(accounts.create(email, saved, "test").id());
        long supervisor = Long.parseLong(
                accounts.create("graph-" + UUID.randomUUID() + "@example.org", saved, "test").id());
        jdbc.update("update members set is_supervisor = true where id = ?", supervisor);
        handover = handover(company);
        joinHandover(supervisor, email);
        writer = login(email);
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

    // ---- 실패한 뒤 수집 끝내기(API-024)로 복구 ----

    @Test
    @DisplayName("Neo4j 장애로 3회 실패한 건을 수집 끝내기로 다시 접수하면 같은 작업으로 정리하고 완료가 된다")
    @EnabledIfEnvironmentVariable(named = NEO4J, matches = ".+")
    void recoversThroughFinishCollectionAfterStoreOutage() throws Exception {
        long otherHandover = handover(company);
        long otherCompanyHandover = handover(otherCompany);
        saveFact(company, handover, 11, "7001", "1,200원");
        saveFact(company, handover, 12, "7002", "1,200원");
        saveFact(company, otherHandover, 11, "7001", "1,200원");
        saveFact(otherCompany, otherCompanyHandover, 11, "7001", "1,200원");
        saveFact(otherCompany, handover, 11, "7001", "1,200원");
        saveApprovedFact(11);
        long cleanup = cleanupJob(11);
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        long rebuild = rebuildJob();
        breakGraph();
        runUntilFailed(cleanup);
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(cleanup));
        assertEquals("failed", caseStatus());
        assertEquals(List.of("11", "12"), draftMaterials(company, handover));

        UUID key = UUID.randomUUID();
        for (UUID each : List.of(key, key, UUID.randomUUID())) {
            finish(each).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.materialStatus").value("processing"))
                    .andExpect(jsonPath("$.queuedCount").value(0));
        }
        assertEquals("waiting/", job(cleanup));
        assertEquals("processing", caseStatus());
        assertEquals(List.of(cleanup, rebuild), graphJobs());

        doCallRealMethod().when(graphPersistenceService).deleteMaterialDrafts(any(), any());
        runAll();
        assertEquals("succeeded/", job(cleanup));
        assertEquals("processing", caseStatus());
        materialService.releaseReadyGraphRebuilds();
        runAll();

        assertEquals("succeeded/", job(rebuild));
        assertEquals("completed", caseStatus());
        assertEquals(List.of(cleanup, rebuild), graphJobs());
        assertRemainingGraph(otherHandover, otherCompanyHandover);
        finish(UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("NOTHING_TO_PROCESS"));
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("마무리 확인만 실패했으면 끝난 정리는 두고 마무리 작업만 다시 실행해 완료가 된다")
    void recoversWhenOnlyFinalCheckFailed() throws Exception {
        stubGraph(false);
        long cleanup = cleanupJob(11);
        runAll();
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        long rebuild = rebuildJob();
        materialService.releaseReadyGraphRebuilds();
        breakGraph();
        runUntilFailed(rebuild);
        assertEquals("failed", caseStatus());
        Object cleanedAt = jdbc.queryForObject("select finished_at from jobs where id = ?", Object.class, cleanup);

        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        assertEquals("processing", caseStatus());
        assertEquals("succeeded/", job(cleanup));
        assertEquals("waiting/", job(rebuild));

        stubGraph(false);
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuild));
        assertEquals("completed", caseStatus());
        assertEquals(cleanedAt,
                jdbc.queryForObject("select finished_at from jobs where id = ?", Object.class, cleanup));
        assertEquals(List.of(cleanup, rebuild), graphJobs());
    }

    @Test
    @DisplayName("정리 하나가 복구돼도 다른 정리가 다시 실패하면 완료가 되지 않는다")
    void staysFailedWhileAnotherCleanupIsUnresolved() throws Exception {
        long recovered = cleanupJob(11);
        long broken = cleanupJob(12);
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        breakGraph();
        runUntilFailed(recovered);
        runUntilFailed(broken);
        assertEquals("failed", caseStatus());

        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        stubGraph(false);
        doThrow(new ServiceUnavailableException("down")).when(graphPersistenceService)
                .deleteMaterialDrafts(any(), eq(List.of("12")));
        runUntilFailed(broken);
        assertEquals("succeeded/", job(recovered));
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("waiting/", job(rebuildJob()));
        assertEquals("failed", caseStatus());

        // 끝난 정리는 다시 접수하지 않고 남은 실패만 다시 실행한다
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        assertEquals("succeeded/", job(recovered));
        assertEquals("waiting/", job(broken));
        stubGraph(false);
        runAll();
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("정리가 복구돼도 함께 접수한 새 파일이 처리 중이면 완료가 되지 않는다")
    void staysProcessingWhileFileIsBeingProcessed() throws Exception {
        long cleanup = cleanupJob(11);
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        breakGraph();
        runUntilFailed(cleanup);
        long file = material("pending", null);

        finish(UUID.randomUUID()).andExpect(status().isAccepted()).andExpect(jsonPath("$.queuedCount").value(1));
        stubGraph(false);
        runAll();
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuildJob()));
        assertEquals("processing", caseStatus());

        jdbc.update("update handover_materials set status = 'succeeded' where id = ?", file);
        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where target_id = ?"
                + " and kind = 'material_process' and handover_id = ?", file, handover);
        materialRoundService.settle(company, handover);
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("파일과 정리가 모두 실패했으면 정리를 복구한 뒤 파일까지 다시 처리해야 완료가 된다")
    void needsFileRetryAfterCleanupRecovers() throws Exception {
        UUID round = UUID.randomUUID();
        long file = material("failed", null);
        long cleanup = cleanupJob(11);
        long processing = materialJob(file, round, "failed");
        long rebuild = finishCollection(round);
        breakGraph();
        runUntilFailed(cleanup);

        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        stubGraph(false);
        runAll();
        assertEquals("succeeded/", job(cleanup));
        assertEquals("failed", caseStatus());
        assertEquals("failed/", job(processing));

        // API-025 실패 파일 다시 처리
        mvc.perform(post("/api/v1/handovers/{id}/materials/{material}/retry", handover, file).cookie(writer)
                .header("Idempotency-Key", UUID.randomUUID())).andExpect(status().isAccepted());
        assertEquals("waiting/", job(processing));
        jdbc.update("update handover_materials set status = 'succeeded' where id = ?", file);
        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where id = ?", processing);
        materialRoundService.settle(company, handover);
        assertEquals("processing", caseStatus());
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuild));
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("수집을 끝내기 전에 실패한 정리도 수집 끝내기가 다시 접수한다")
    void requeuesCleanupThatFailedBeforeFinishing() throws Exception {
        long cleanup = cleanupJob(11);
        breakGraph();
        runUntilFailed(cleanup);
        assertEquals("collecting", caseStatus());

        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        assertEquals("waiting/", job(cleanup));
        stubGraph(false);
        runAll();
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("동시에 수집을 끝내도 작업은 늘지 않고, 다른 건과 다른 회사의 실패는 건드리지 않는다")
    void concurrentRequestsRequeueOnceWithinOwnHandover() throws Exception {
        long cleanup = cleanupJob(11);
        finish(UUID.randomUUID()).andExpect(status().isAccepted());
        breakGraph();
        runUntilFailed(cleanup);
        long otherHandoverJob = failedJob(company, handover(company), 11L, null);
        long otherCompanyJob = failedJob(otherCompany, handover(otherCompany), 11L, null);
        List<Long> before = graphJobs();

        Callable<Integer> request = () -> finish(UUID.randomUUID()).andReturn().getResponse().getStatus();
        try (var executor = Executors.newFixedThreadPool(4)) {
            for (var response : executor.invokeAll(List.of(request, request, request, request)))
                assertEquals(202, response.get());
        }

        assertEquals(before, graphJobs());
        assertEquals("waiting/", job(cleanup));
        assertEquals("processing", caseStatus());
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(otherHandoverJob));
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(otherCompanyJob));
    }

    @Test
    @DisplayName("같은 자료의 새 정리와 마무리가 성공하면 예전 실패 기록이 완료를 막지 않는다")
    void laterSuccessForSameMaterialResolvesOldFailures() {
        stubGraph(false);
        long oldCleanup = failedJob(company, handover, 11L, null);
        long oldRebuild = failedJob(company, handover, null, "{\"cleanupJobIds\": [\"" + oldCleanup + "\"]}");
        jdbc.update("update jobs set finished_at = now() - interval '1 hour' where id in (?, ?)",
                oldCleanup, oldRebuild);
        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);

        // 다른 자료의 성공은 이 실패를 해결하지 못한다
        cleanupJob(12);
        runAll();
        assertEquals("failed", caseStatus());

        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        cleanupJob(11);
        runAll();
        // 정리는 복구됐지만 마무리 확인은 아직이다
        assertEquals("failed", caseStatus());

        long rebuild = finishCollection(UUID.randomUUID());
        materialService.releaseReadyGraphRebuilds();
        runAll();
        assertEquals("succeeded/", job(rebuild));
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(oldCleanup));
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(oldRebuild));
        assertEquals("completed", caseStatus());
    }

    // ---- 도우미 ----

    private void stubGraph(boolean remaining) {
        doNothing().when(graphPersistenceService).deleteMaterialDrafts(any(), any());
        doReturn(remaining).when(graphPersistenceService).hasMaterialDrafts(eq(scope(company, handover)), any());
    }

    private void breakGraph() {
        doThrow(new ServiceUnavailableException("down")).when(graphPersistenceService)
                .deleteMaterialDrafts(any(), any());
    }

    // 다시 시도할 때까지 기다리는 시간을 건너뛴다
    private void runUntilFailed(long job) {
        for (int attempt = 0; attempt < 3; attempt++) {
            jdbc.update("update jobs set run_at = now() where id = ? and status = 'waiting'", job);
            runAll();
        }
        assertEquals("failed/GRAPH_STORE_UNAVAILABLE", job(job));
    }

    private ResultActions finish(UUID key) throws Exception {
        return mvc.perform(post("/api/v1/handovers/{id}/collection/finish", handover).cookie(writer)
                .header("Idempotency-Key", key));
    }

    private Cookie login(String email) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"password\":\"test\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    // 책임자와 작성자(A)가 있는 건으로 만든다
    private void joinHandover(long supervisor, String email) {
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role)"
                + " values (?, ?, ?, 'supervisor')", company, handover, supervisor);
        long invitation = insert("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                                         sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, 'predecessor', ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?)
                returning id
                """, company, handover, email, UUID.randomUUID().toString(), supervisor, member);
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, 'predecessor', ?)
                """, company, handover, member, invitation);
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

    // material: 마무리 작업이면 null, payload: 정리 작업이면 null
    private long failedJob(long company, long handover, Long material, String payload) {
        return insert("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key,
                                  payload, attempts, error_code, finished_at)
                values (?, ?, 'graph_build', 'failed', ?, ?, gen_random_uuid(), ?, cast(? as jsonb), 3,
                        'GRAPH_STORE_UNAVAILABLE', now()) returning id
                """, company, handover, material == null ? null : "material", material,
                "failed/" + UUID.randomUUID(), payload == null ? "{}" : payload);
    }

    private long rebuildJob() {
        return jdbc.queryForObject("select id from jobs where handover_id = ? and kind = 'graph_build'"
                + " and target_type is null", Long.class, handover);
    }

    private List<Long> graphJobs() {
        return jdbc.queryForList("select id from jobs where handover_id = ? and kind = 'graph_build' order by id",
                Long.class, handover);
    }

    // 수집 끝내기(API-024)처럼 마무리 작업을 등록하고 처리 중으로 바꾼다
    private long finishCollection(UUID round) {
        transactions.executeWithoutResult(status -> {
            assertEquals(1, handoverMaterialRepository.enqueueGraphRebuild(company, handover, round));
            jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        });
        return jdbc.queryForObject("select id from jobs where handover_id = ? and kind = 'graph_build'"
                + " and round_key = ?",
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
