package com.nagalge.domain.knowledge;

import com.nagalge.domain.document.dto.DraftAiDto.ConfirmedValue;
import com.nagalge.domain.document.dto.DraftAiDto.DraftAnswer;
import com.nagalge.domain.document.dto.DraftAiDto.Question;
import com.nagalge.domain.document.dto.DraftAiDto.WriteDraft;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.service.DraftAiClient;
import com.nagalge.domain.document.service.DraftJobScheduler;
import com.nagalge.domain.document.service.DraftJobWorker;
import com.nagalge.domain.document.service.DraftJobWorker.DraftInput;
import com.nagalge.domain.document.service.DraftResultService;
import com.nagalge.domain.knowledge.dto.DraftGraphRound;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.DraftGraphJobWorker;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.LatestConfirmation;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {"nagalge.graph.work-edit-poll-interval=1d", "nagalge.ai.draft-enabled=true"})
@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
class DraftGraphJobIntegrationTest {
    private static final String LATEST_ITEM = "401";
    private static final LocalDate DECIDED_ON = LocalDate.of(2026, 12, 1);

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired Driver driver;
    @Autowired GraphPersistenceService graphPersistenceService;
    @Autowired DraftGraphJobWorker draftGraphJobWorker;
    @Autowired DraftJobWorker draftJobWorker;
    @Autowired DraftResultService draftResultService;
    @MockitoSpyBean GraphDraftUpdateService graphDraftUpdateService;
    @MockitoBean DraftAiClient draftAiClient;
    @MockitoBean DraftJobScheduler draftJobScheduler;

    private long companyId;
    private long handoverId;
    private long memberId;
    private String questionId;
    private Scope scope;
    private Candidate previous;
    private Candidate latest;
    private UUID roundKey;

    @BeforeEach
    void seed() {
        companyId = insert("insert into companies (name, request_key) values ('최신본 반영', ?) returning id",
                UUID.randomUUID());
        handoverId = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, ?, 'drafting', 'processed') returning id
                """, companyId, UUID.randomUUID());
        memberId = insert("""
                insert into members (company_id, email, password_hash) values (?, ?, 'test-only') returning id
                """, companyId, UUID.randomUUID() + "@example.org");
        questionId = Long.toString(insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', 1, '단가', true) returning id
                """, companyId, handoverId));
        scope = new Scope(Long.toString(companyId), Long.toString(handoverId));
        previous = saveCandidate("1,200원", "구단가표.xlsx", "2행");
        latest = saveCandidate("1,500원", "신단가표.xlsx", "5행");
        graphDraftUpdateService.confirmLatest(scope, new LatestConfirmation(LATEST_ITEM, 1, previous.factId(),
                List.of(previous.factId(), latest.factId())));
        roundKey = UUID.randomUUID();
    }

    @AfterEach
    void cleanUp() {
        if (scope != null) {
            driver.executableQuery("MATCH (node {companyId: $companyId, handoverId: $handoverId}) DETACH DELETE node")
                    .withParameters(Map.of("companyId", scope.companyId(), "handoverId", scope.handoverId()))
                    .execute();
        }
        jdbcTemplate.update("delete from handovers where company_id = ? and id = ?", companyId, handoverId);
        jdbcTemplate.update("delete from members where company_id = ? and id = ?", companyId, memberId);
        jdbcTemplate.update("delete from companies where id = ?", companyId);
    }

    @Test
    @DisplayName("최신본과 이전 출처를 Neo4j에 반영한 뒤 같은 회차의 초안을 저장한다")
    void startsDraftAfterSavingGraph() {
        var round = round(List.of(confirmLatest()));
        assertTrue(draftGraphJobWorker.enqueue(companyId, handoverId, roundKey, round));
        assertEquals(0, draftCount());

        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("succeeded", graphJobStatus());
        assertEquals(1, draftCount());

        when(draftAiClient.writeDraft(any(), anyString())).thenAnswer(call -> {
            var request = call.getArgument(0, WriteDraft.class);
            assertEquals(round.draft().questions(), request.questions());
            assertEquals(round.draft().confirmedValues(), request.confirmedValues());
            var selection = graphDraftUpdateService.findLatest(scope, LATEST_ITEM).orElseThrow();
            assertEquals("1,500원", selection.latest().value());
            assertEquals(latest.chunkId(), selection.latest().sources().getFirst().chunkId());
            assertEquals("1,200원", selection.previous().getFirst().value());
            assertEquals(previous.chunkId(), selection.previous().getFirst().sources().getFirst().chunkId());
            return new WrittenDraft("job05-test",
                    List.of(new DraftAnswer(questionId, "1,500원", List.of(latest.chunkId()))), List.of(), List.of());
        });
        var run = draftJobWorker.runNext(Duration.ofMinutes(2)).orElseThrow();
        assertEquals(roundKey, run.job().roundKey());
        draftResultService.save(run);
        assertEquals("1,500원", jdbcTemplate.queryForObject(
                "select draft_content from work_items where handover_id = ?", String.class, handoverId));
        assertEquals(latest.chunkId(), jdbcTemplate.queryForObject(
                "select chunk_id::text from work_item_sources where handover_id = ?", String.class, handoverId));
    }

    @Test
    @DisplayName("두 번째 확정의 출처가 없으면 앞선 그래프 변경도 취소하고 JOB-06을 등록하지 않는다")
    void rollsBackWholeRoundOnGraphFailure() {
        var missingSource = new LatestConfirmation("402", 2, "missing-fact", List.of("missing-fact"));
        draftGraphJobWorker.enqueue(companyId, handoverId, roundKey, round(List.of(confirmLatest(), missingSource)));

        assertTrue(draftGraphJobWorker.runNext());

        assertEquals("failed", graphJobStatus());
        assertEquals(0, draftCount());
        assertEquals(previous.factId(), graphDraftUpdateService.findLatest(scope, LATEST_ITEM)
                .orElseThrow().latest().factId());
        verifyNoInteractions(draftAiClient);
    }

    @Test
    @DisplayName("Neo4j 장애 중에는 초안을 등록하지 않고 같은 회차를 다시 실행해도 한 번만 등록한다")
    void retriesGraphWithoutDuplicatingDraft() {
        var round = round(List.of(confirmLatest()));
        assertTrue(draftGraphJobWorker.enqueue(companyId, handoverId, roundKey, round));
        doThrow(new ServiceUnavailableException("test outage")).doCallRealMethod()
                .when(graphDraftUpdateService).confirmLatestRound(scope, round.confirmations());

        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("waiting", graphJobStatus());
        assertEquals(0, draftCount());
        assertFalse(draftGraphJobWorker.runNext());

        makeGraphJobReady();
        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("succeeded", graphJobStatus());
        assertEquals(1, draftCount());
        assertFalse(draftGraphJobWorker.enqueue(companyId, handoverId, roundKey, round));

        // 완료를 다시 처리해도 같은 Neo4j 버전과 PostgreSQL 초안 작업을 재사용한다.
        makeGraphJobReady();
        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("succeeded", graphJobStatus());
        assertEquals(1, draftCount());
        assertEquals(2, graphDraftUpdateService.findLatest(scope, LATEST_ITEM).orElseThrow().savedVersion());
        verifyNoInteractions(draftAiClient);
    }

    private DraftGraphRound round(List<LatestConfirmation> confirmations) {
        var input = new DraftInput(List.of(new Question(questionId, "업무", "단가", true)),
                List.of(new ConfirmedValue(questionId, "1,500원", DECIDED_ON, List.of(latest.chunkId()))));
        return new DraftGraphRound(confirmations, input);
    }

    private LatestConfirmation confirmLatest() {
        return new LatestConfirmation(LATEST_ITEM, 2, latest.factId(), List.of(previous.factId(), latest.factId()));
    }

    private Candidate saveCandidate(String value, String fileName, String location) {
        long materialId = insert("""
                insert into handover_materials
                    (company_id, handover_id, origin, file_name, file_format, size_bytes, content_hash, status, added_by)
                values (?, ?, 'upload', ?, 'xlsx', 1, ?, 'succeeded', ?) returning id
                """, companyId, handoverId, fileName, UUID.randomUUID().toString(), memberId);
        String chunkId = Long.toString(insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 1, ?, ?) returning id
                """, companyId, handoverId, materialId, value, location));
        var request = new GraphExtractionRequest(scope, Long.toString(materialId),
                List.of(new Chunk(chunkId, value, location)),
                List.of(new GraphExtractionRequest.Question(questionId, "업무", "단가", true)));
        var response = new GraphExtractionResponse(List.of(new Fact(questionId, "단가", value,
                DECIDED_ON.toString(), Map.of(), List.of(chunkId))), List.of());
        assertEquals(1, graphPersistenceService.saveDraft(request, response,
                new MaterialSource(fileName, DECIDED_ON)).savedFactCount());
        String factId = graphPersistenceService.findDraft(scope).stream()
                .filter(fact -> fact.materialId().equals(Long.toString(materialId)))
                .findFirst().orElseThrow().factId();
        return new Candidate(factId, chunkId);
    }

    private long insert(String sql, Object... arguments) {
        return jdbcTemplate.queryForObject(sql, Long.class, arguments);
    }

    private int draftCount() {
        return jdbcTemplate.queryForObject("""
                select count(*) from jobs where handover_id = ? and round_key = ? and kind = 'draft'
                """, Integer.class, handoverId, roundKey);
    }

    private String graphJobStatus() {
        return jdbcTemplate.queryForObject("""
                select status from jobs where handover_id = ? and round_key = ? and kind = 'graph_update'
                """, String.class, handoverId, roundKey);
    }

    private void makeGraphJobReady() {
        jdbcTemplate.update("""
                update jobs set status = 'waiting', run_at = now(), finished_at = null
                where handover_id = ? and round_key = ? and kind = 'graph_update'
                """, handoverId, roundKey);
    }

    private record Candidate(String factId, String chunkId) {}
}
