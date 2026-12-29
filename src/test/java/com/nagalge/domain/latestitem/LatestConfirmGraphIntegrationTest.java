package com.nagalge.domain.latestitem;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.DraftGraphJobWorker;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.latestitem.dto.LatestItemDto.Confirm;
import com.nagalge.domain.latestitem.dto.LatestItemDto.Selection;
import com.nagalge.domain.latestitem.service.LatestItemService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

// API-028에서 JOB-05를 거쳐 JOB-06 등록까지. 실제 Neo4j에 반영한다
@SpringBootTest(properties = "nagalge.graph.work-edit-poll-interval=1d")
@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
class LatestConfirmGraphIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired Driver driver;
    @Autowired GraphPersistenceService graphPersistenceService;
    @Autowired GraphDraftUpdateService graphDraftUpdateService;
    @Autowired DraftGraphJobWorker draftGraphJobWorker;
    @Autowired LatestItemService latestItemService;

    private long company, handover, member, item;
    private String question;
    private Scope scope;

    @BeforeEach
    void setup() {
        jdbc.update("update jobs set run_at = 'infinity' where kind = 'graph_update' and finished_at is null");
        company = insert("insert into companies (name, request_key) values ('회사', gen_random_uuid()) returning id");
        member = insert("""
                insert into members (company_id, email, password_hash, is_supervisor)
                values (?, ?, 'test-only', true) returning id
                """, company, UUID.randomUUID() + "@example.org");
        handover = insert("""
                insert into handovers (company_id, request_key, status, material_status, direct_write_at)
                values (?, gen_random_uuid(), 'drafting', 'completed', now()) returning id
                """, company);
        insert("""
                insert into handover_access (company_id, handover_id, member_id, role)
                values (?, ?, ?, 'supervisor') returning id
                """, company, handover, member);
        question = Long.toString(insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', 1, '결제일', true) returning id
                """, company, handover));
        insert("""
                insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, finished_at)
                values (?, ?, 'latest_pick', 'succeeded', gen_random_uuid(), ?, now()) returning id
                """, company, handover, UUID.randomUUID().toString());
        item = insert("""
                insert into latest_items (company_id, handover_id, label, subject, status)
                values (?, ?, '결제일', '', 'waiting') returning id
                """, company, handover);
        scope = new Scope(Long.toString(company), Long.toString(handover));
    }

    @AfterEach
    void cleanUp() {
        driver.executableQuery("match (node {companyId: $companyId}) detach delete node")
                .withParameters(Map.of("companyId", Long.toString(company))).execute();
        jdbc.update("delete from handovers where company_id = ? and id = ?", company, handover);
    }

    @Test
    @DisplayName("확정한 값이 그래프의 최신 값이 되고 초안 작업이 등록된다")
    void reachesGraphAndDraft() {
        long old = saveCandidate("매월 10일", LocalDate.of(2026, 9, 10));
        saveCandidate("매월 15일", LocalDate.of(2026, 11, 15));

        var confirmed = latestItemService.confirm(Long.toString(member), Long.toString(handover), UUID.randomUUID(),
                new Confirm(List.of(new Selection(Long.toString(item), Long.toString(old)))));
        assertTrue(draftGraphJobWorker.runNext());

        assertEquals("succeeded", jdbc.queryForObject("select status from jobs where id = ?", String.class,
                Long.parseLong(confirmed.jobId())));
        var latest = graphDraftUpdateService.findLatest(scope, Long.toString(item)).orElseThrow();
        assertEquals("매월 10일", latest.latest().value());
        assertEquals(1, latest.previous().size());
        assertEquals(1, jdbc.queryForObject("select count(*) from jobs where handover_id = ? and kind = 'draft'",
                Integer.class, handover));
    }

    @Test
    @DisplayName("다시 확정하면 그래프 반영 후 보완 질문만 같은 회차에 한 번 등록한다")
    void registersOneFollowupAfterReconfirming() {
        long jobId = queueReconfirmation();
        assertEquals(0, followups(jobId));

        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("succeeded", jobStatus(jobId));
        assertEquals("매월 15일", graphDraftUpdateService.findLatest(scope, Long.toString(item))
                .orElseThrow().latest().value());
        assertEquals(1, followups(jobId));

        jdbc.update("update jobs set status = 'waiting', finished_at = null, run_at = now() where id = ?", jobId);
        assertTrue(draftGraphJobWorker.runNext());
        assertEquals(1, followups(jobId));
        assertEquals(1, jdbc.queryForObject("select count(*) from jobs where handover_id = ? and kind = 'draft'",
                Integer.class, handover));
    }

    @Test
    @DisplayName("다시 확정한 자료가 그래프에서 사라졌으면 보완 질문을 등록하지 않는다")
    void skipsFollowupWhenReconfirmationFails() {
        long jobId = queueReconfirmation();
        driver.executableQuery("""
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId, value: '매월 15일'})
                DETACH DELETE fact
                """).withParameters(Map.of("companyId", scope.companyId(), "handoverId", scope.handoverId()))
                .execute();

        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("failed", jobStatus(jobId));
        assertEquals(0, followups(jobId));
        assertEquals("매월 10일", graphDraftUpdateService.findLatest(scope, Long.toString(item))
                .orElseThrow().latest().value());
    }

    private long queueReconfirmation() {
        long previous = saveCandidate("매월 10일", LocalDate.of(2026, 9, 10));
        long selected = saveCandidate("매월 15일", LocalDate.of(2026, 11, 15));
        confirm(previous);
        assertTrue(draftGraphJobWorker.runNext());
        jdbc.update("""
                update latest_items set status = 'reconfirm', confirmed_at = null, confirmed_by = null where id = ?
                """, item);
        return confirm(selected);
    }

    private long confirm(long candidateId) {
        var result = latestItemService.confirm(Long.toString(member), Long.toString(handover), UUID.randomUUID(),
                new Confirm(List.of(new Selection(Long.toString(item), Long.toString(candidateId)))));
        return Long.parseLong(result.jobId());
    }

    private String jobStatus(long jobId) {
        return jdbc.queryForObject("select status from jobs where id = ?", String.class, jobId);
    }

    private int followups(long graphJobId) {
        return jdbc.queryForObject("""
                select count(*) from jobs
                where handover_id = ? and kind = 'followup' and round_key = (select round_key from jobs where id = ?)
                """, Integer.class, handover, graphJobId);
    }

    private long saveCandidate(String value, LocalDate decidedOn) {
        long material = insert("""
                insert into handover_materials
                    (company_id, handover_id, origin, file_name, file_format, size_bytes, content_hash, status, added_by)
                values (?, ?, 'upload', ?, 'pdf', 1, ?, 'succeeded', ?) returning id
                """, company, handover, value + ".pdf", UUID.randomUUID().toString().replace("-", "").repeat(2), member);
        long chunk = insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 1, ?, '1쪽') returning id
                """, company, handover, material, value);
        String chunkId = Long.toString(chunk);
        var request = new GraphExtractionRequest(scope, Long.toString(material),
                List.of(new Chunk(chunkId, value, "1쪽")), List.of(new Question(question, "업무", "결제일", true)));
        var response = new GraphExtractionResponse(List.of(new Fact(
                question, "결제일", value, decidedOn.toString(), Map.of(), List.of(chunkId))), List.of());
        assertEquals(1, graphPersistenceService.saveDraft(
                request, response, new MaterialSource(value + ".pdf", decidedOn)).savedFactCount());

        return insert("""
                insert into latest_candidates (company_id, handover_id, latest_item_id, chunk_id, value_text, decided_on)
                values (?, ?, ?, ?, ?, ?) returning id
                """, company, handover, item, chunk, value, decidedOn);
    }

    private long insert(String sql, Object... values) {
        return jdbc.queryForObject(sql, Long.class, values);
    }
}
