package com.nagalge.domain.document.service;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;
import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.dto.FollowupAiDto.PlannedFollowups;
import com.nagalge.domain.document.dto.FollowupAiDto.FollowupResult;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import com.nagalge.domain.document.service.FollowupResultService.RejectedFollowupResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class FollowupResultVerificationTest {
    private static final OffsetDateTime CALLED_AT = OffsetDateTime.parse("2026-12-29T13:00:00+09:00");

    @Autowired JdbcTemplate jdbc;
    @Autowired FollowupJobRepository jobs;
    @Autowired FollowupItemRepository items;
    @Autowired FollowupResultService results;

    private long company;
    private long member;
    private long handover;
    private long chunk;

    @BeforeEach
    void setUp() {
        company = insert("insert into companies (name, request_key) values ('Followup result', ?) returning id",
                UUID.randomUUID());
        member = insert("insert into members (company_id, email, password_hash) values (?, ?, 'fixture') returning id",
                company, UUID.randomUUID() + "@example.test");
        handover = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, ?, 'drafting', 'processed') returning id
                """, company, UUID.randomUUID());
        long material = insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format,
                                                size_bytes, content_hash, status, added_by)
                values (?, ?, 'upload', 'sample.txt', 'txt', 1, 'fixture', 'succeeded', ?) returning id
                """, company, handover, member);
        chunk = insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 0, '매월 25일', '첫 줄') returning id
                """, company, handover, material);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id = ?", company);
        jdbc.update("delete from members where company_id = ?", company);
        jdbc.update("delete from companies where id = ?", company);
    }

    @Test
    void savesFillWithSourceAndQuestionTogether() {
        long filled = item(1, "");
        long asked = item(2, "");
        long omitted = item(3, "");
        var run = emptyRun(fill(filled, "매월 25일", chunk), ask(asked, "담당자는 누구인가요?"));

        results.save(run);

        assertEquals("매월 25일", text("content", filled));
        assertEquals("", text("draft_content", filled));
        assertEquals("material", text("source_type", filled));
        assertEquals("1", text("lock_version", filled));
        assertEquals(1, count("select count(*) from work_item_sources where work_item_id = ? and chunk_id = ?",
                filled, chunk));
        assertEquals(List.of("empty_item"), waitingTriggers(asked));
        assertEquals("", text("content", omitted));
        assertTrue(waitingTriggers(omitted).isEmpty());
        assertEquals("succeeded", jobStatus());
    }

    @Test
    void keepsWhatAuthorWroteWhileAiWasAnswering() {
        long edited = item(1, "");
        long editedAsk = item(2, "");
        long untouched = item(3, "");
        var run = emptyRun(fill(edited, "매월 25일", chunk), ask(editedAsk, "담당자는 누구인가요?"),
                fill(untouched, "매월 25일", chunk));
        jdbc.update("update work_items set content = '작성자 글', lock_version = lock_version + 1 where id in (?, ?)",
                edited, editedAsk);

        results.save(run);

        assertEquals("작성자 글", text("content", edited));
        assertEquals("작성자 글", text("content", editedAsk));
        assertTrue(waitingTriggers(editedAsk).isEmpty());
        assertEquals("매월 25일", text("content", untouched));
        assertEquals("succeeded", jobStatus());
    }

    @Test
    void keepsExistingWaitingQuestion() {
        long asked = item(1, "");
        waitingQuestion(asked, "먼저 만든 질문");

        results.save(emptyRun(ask(asked, "새 질문")));

        assertEquals(List.of("먼저 만든 질문"), jdbc.queryForList(
                "select question_text from followup_questions where handover_id = ?", String.class, handover));
        assertEquals("succeeded", jobStatus());
    }

    @Test
    void deletesWaitingQuestionWhenItemIsFilled() {
        long filled = item(1, "");
        long other = item(2, "");
        waitingQuestion(filled, "먼저 만든 질문");
        waitingQuestion(other, "다른 문항 질문");

        results.save(emptyRun(fill(filled, "매월 25일", chunk)));

        assertEquals("매월 25일", text("content", filled));
        assertEquals(0, count("""
                select count(*) from followup_questions f join work_items w
                  on w.handover_id = f.handover_id and w.question_id = f.question_id
                where w.id = ?
                """, filled));
        assertEquals(List.of("empty_item"), waitingTriggers(other));
    }

    @Test
    void skipsFillWhenSourceIsGone() {
        long filled = item(1, "");
        var run = emptyRun(fill(filled, "매월 25일", chunk));
        jdbc.update("delete from chunks where id = ?", chunk);

        results.save(run);

        assertEquals("", text("content", filled));
        assertEquals("succeeded", jobStatus());
    }

    @Test
    void rejectionOnlyAsksAboutWrittenItems() {
        long asked = item(1, "작성자 글 1");
        long wronglyFilled = item(2, "작성자 글 2");
        long empty = item(3, "");
        jobs.enqueueForRejection(company, handover, rejection(1));

        results.save(run(ask(asked, "담당자도 적어 주세요"), fill(wronglyFilled, "매월 25일", chunk),
                ask(empty, "지급일은 언제인가요?")));

        assertEquals("작성자 글 1", text("content", asked));
        assertEquals("작성자 글 2", text("content", wronglyFilled));
        assertEquals(List.of("rejection"), waitingTriggers(asked));
        assertEquals(List.of("empty_item"), waitingTriggers(empty));
        assertEquals("succeeded", jobStatus());
    }

    @Test
    void savesNothingWhenHandoverOrRejectionChanged() {
        long first = item(1, "");
        var run = emptyRun(fill(first, "매월 25일", chunk));
        jdbc.update("update handovers set status = 'approval_pending' where id = ?", handover);
        assertThrows(RejectedFollowupResult.class, () -> results.save(run));
        assertEquals("", text("content", first));
        assertEquals("running", jobStatus());

        jdbc.update("update handovers set status = 'drafting' where id = ?", handover);
        jdbc.update("delete from jobs where handover_id = ?", handover);
        jobs.enqueueForRejection(company, handover, rejection(1));
        var rejectedRun = run(ask(first, "지급일은 언제인가요?"));
        rejection(2);
        assertThrows(RejectedFollowupResult.class, () -> results.save(rejectedRun));
        assertTrue(waitingTriggers(first).isEmpty());
        assertEquals("running", jobStatus());
    }

    @Test
    void rollsBackEverythingWhenLeaseIsLost() {
        long first = item(1, "");
        long second = item(2, "");
        var run = emptyRun(fill(first, "매월 25일", chunk), ask(second, "담당자는 누구인가요?"));
        jdbc.update("update jobs set lease_token = ? where handover_id = ?", UUID.randomUUID(), handover);

        assertThrows(RejectedFollowupResult.class, () -> results.save(run));

        assertEquals("", text("content", first));
        assertTrue(waitingTriggers(second).isEmpty());
    }

    @Test
    @DisplayName("보완 질문 결과와 함께 AI 호출과 도구 호출 기록을 저장한다")
    void savesAiCallsWithResult() {
        long asked = item(1, "");

        results.save(emptyRun(ask(asked, "담당자는 누구인가요?")));

        assertEquals(1, savedToolCalls());
    }

    @Test
    @DisplayName("결과를 저장하지 못하면 AI 호출 기록도 남기지 않는다")
    void savesNoAiCallsWhenResultIsRejected() {
        long asked = item(1, "");
        var run = emptyRun(ask(asked, "담당자는 누구인가요?"));
        jdbc.update("update jobs set lease_token = ? where handover_id = ?", UUID.randomUUID(), handover);

        assertThrows(RejectedFollowupResult.class, () -> results.save(run));

        assertEquals(0, count("select count(*) from ai_calls where handover_id = ?", handover));
    }

    @Test
    void rejectsMalformedResponse() {
        long first = item(1, "");
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());
        var claimed = run();
        for (var bad : List.of(
                List.of(ask(first, "질문"), ask(first, "질문")),
                List.of(ask(Long.MAX_VALUE, "질문")),
                List.of(ask(first, " ")),
                List.of(new FollowupResult("" + first, "fill", "매월 25일", List.of(), null)),
                List.of(new FollowupResult("" + first, "hold", null, null, null)))) {
            var run = new FollowupRun(claimed.job(), claimed.targets(),
                    new PlannedFollowups("verification", bad, List.of(), List.of()));
            assertThrows(RejectedFollowupResult.class, () -> results.save(run));
        }
        assertEquals("", text("content", first));
        assertTrue(waitingTriggers(first).isEmpty());
        assertEquals("running", jobStatus());
    }

    private FollowupRun emptyRun(FollowupResult... answers) {
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());
        return run(answers);
    }

    /** 지금 항목 상태로 AI에 보낸 것처럼 만든다. */
    private FollowupRun run(FollowupResult... answers) {
        var job = jobs.claimNext(Duration.ofMinutes(2)).orElseThrow();
        assertEquals(handover, job.handoverId());
        return new FollowupRun(job, items.findItems(company, handover),
                new PlannedFollowups("verification", List.of(answers), List.of(aiCall()), List.of(toolCall())));
    }

    private FollowupResult fill(long item, String content, long chunkId) {
        return new FollowupResult("" + item, "fill", content, List.of("" + chunkId), null);
    }

    private FollowupResult ask(long item, String question) {
        return new FollowupResult("" + item, "ask", null, null, question);
    }

    private long item(int order, String content) {
        long question = insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', ?, '정산', true) returning id
                """, company, handover, order);
        return insert("""
                insert into work_items (company_id, handover_id, question_id, content) values (?, ?, ?, ?) returning id
                """, company, handover, question, content);
    }

    private void waitingQuestion(long item, String text) {
        jdbc.update("""
                insert into followup_questions (company_id, handover_id, question_id, question_text, "trigger", status)
                select company_id, handover_id, question_id, ?, 'empty_item', 'waiting' from work_items where id = ?
                """, text, item);
    }

    private long rejection(int requestNo) {
        return insert("""
                insert into approval_requests (company_id, handover_id, request_no, content, status,
                                               requested_by, decided_by, decided_at, reject_reason)
                values (?, ?, ?, '{}'::jsonb, 'rejected', ?, ?, now(), '담당자가 빠졌어요') returning id
                """, company, handover, requestNo, member, member);
    }

    private List<String> waitingTriggers(long item) {
        return jdbc.queryForList("""
                select f."trigger" from followup_questions f join work_items w
                  on w.handover_id = f.handover_id and w.question_id = f.question_id
                where w.id = ? and f.status = 'waiting'
                """, String.class, item);
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    // 보완 질문의 AI 호출에 연결되어 저장된 도구 호출 수
    private int savedToolCalls() {
        return count("""
                select count(*) from ai_calls c join ai_tool_calls t on t.ai_call_id = c.id
                where c.handover_id = ? and c.purpose = 'followup' and c.message_id is null
                """, handover);
    }

    private String text(String column, long item) {
        return jdbc.queryForObject("select " + column + " from work_items where id = ?", String.class, item);
    }

    private String jobStatus() {
        return jdbc.queryForObject("select status from jobs where handover_id = ?", String.class, handover);
    }

    private static AiCall aiCall() {
        return new AiCall(
                "c1", "followup", "model", "followup-1", "none", CALLED_AT, 1300, 90, 0, 0,
                new BigDecimal("0.006"), null, 3200, "success", null, "trace");
    }

    private static ToolCall toolCall() {
        return new ToolCall(
                "c1", "verification", "find_evidence", "chunk:1", Map.of("limit", 20), "success", CALLED_AT);
    }
}
