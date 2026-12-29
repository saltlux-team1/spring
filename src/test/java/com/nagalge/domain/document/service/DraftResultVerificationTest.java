package com.nagalge.domain.document.service;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;
import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.repository.DraftJobRepository.ClaimedDraftJob;
import com.nagalge.domain.document.dto.DraftAiDto.DraftAnswer;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.service.DraftJobWorker.DraftRun;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class DraftResultVerificationTest {
    private static final OffsetDateTime CALLED_AT = OffsetDateTime.parse("2026-12-29T13:00:00+09:00");

    @Autowired JdbcTemplate jdbc;
    @Autowired DraftJobRepository jobs;
    @Autowired DraftResultService results;
    @Autowired ObjectMapper json;

    @Test
    void rollsBackPartialSaveThenSavesDraftAndValidSourceTogether() {
        long company = jdbc.queryForObject("insert into companies (name, request_key) values (?, ?) returning id",
                Long.class, "Draft result smoke", UUID.randomUUID());
        try {
            long member = jdbc.queryForObject("""
                    insert into members (company_id, email, password_hash) values (?, ?, 'fixture') returning id
                    """, Long.class, company, UUID.randomUUID() + "@example.test");
            long handover = jdbc.queryForObject("""
                    insert into handovers (company_id, request_key, status, material_status)
                    values (?, ?, 'drafting', 'processed') returning id
                    """, Long.class, company, UUID.randomUUID());
            long first = question(company, handover, 1);
            long second = question(company, handover, 2);
            long material = jdbc.queryForObject("""
                    insert into handover_materials (company_id, handover_id, origin, file_name, file_format,
                                                    size_bytes, content_hash, status, added_by)
                    values (?, ?, 'upload', 'sample.txt', 'txt', 1, 'fixture', 'succeeded', ?) returning id
                    """, Long.class, company, handover, member);
            long chunk = jdbc.queryForObject("""
                    insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                    values (?, ?, ?, 0, '14:00', '첫 줄') returning id
                    """, Long.class, company, handover, material);
            UUID round = UUID.randomUUID();
            assertTrue(jobs.enqueue(company, handover, round, json.valueToTree(Map.of(
                    "questions", List.of(Map.of("questionId", "" + first), Map.of("questionId", "" + second)),
                    "confirmedValues", List.of()))));
            ClaimedDraftJob job = jobs.claimNext(Duration.ofMinutes(2)).orElseThrow();
            assertEquals(round, job.roundKey());
            var answer = new DraftAnswer("" + first, "14:00", List.of("" + chunk));
            var badAnswer = new DraftAnswer("" + second, "없는 출처", List.of("" + Long.MAX_VALUE));
            assertThrows(DraftResultService.RejectedDraftResult.class,
                    () -> results.save(run(job, answer, badAnswer)));
            assertEquals(0, jdbc.queryForObject("select count(*) from work_items where handover_id = ?",
                    Integer.class, handover));
            assertEquals("running", jdbc.queryForObject("select status from jobs where id = ?",
                    String.class, job.id()));
            assertEquals(0, followupJobs(handover, round));
            // 결과를 저장하지 못하면 AI 호출 기록도 함께 취소된다
            assertEquals(0, savedToolCalls(handover));

            results.save(run(job, answer, new DraftAnswer("" + second, null, List.of())));
            assertEquals("succeeded", jdbc.queryForObject("select status from jobs where id = ?", String.class, job.id()));
            assertEquals(2, jdbc.queryForObject("select count(*) from work_items where handover_id = ?",
                    Integer.class, handover));
            assertEquals(1, jdbc.queryForObject("""
                    select count(*) from work_item_sources s join work_items w on w.id = s.work_item_id
                    where s.handover_id = ? and s.chunk_id = ? and s.target = 'content'
                      and w.draft_content = '14:00' and w.content = '14:00' and w.source_type = 'material'
                    """, Integer.class, handover, chunk));
            assertEquals(1, followupJobs(handover, round));
            assertEquals(1, savedToolCalls(handover));
        } finally {
            jdbc.update("delete from handovers where company_id = ?", company);
            jdbc.update("delete from members where company_id = ?", company);
            jdbc.update("delete from companies where id = ?", company);
        }
    }

    private int followupJobs(long handover, UUID round) {
        return jdbc.queryForObject("""
                select count(*) from jobs
                where handover_id = ? and round_key = ? and kind = 'followup' and status = 'waiting'
                """, Integer.class, handover, round);
    }

    // 초안의 AI 호출에 연결되어 저장된 도구 호출 수
    private int savedToolCalls(long handover) {
        return jdbc.queryForObject("""
                select count(*) from ai_calls c join ai_tool_calls t on t.ai_call_id = c.id
                where c.handover_id = ? and c.purpose = 'draft' and c.message_id is null
                """, Integer.class, handover);
    }

    private long question(long company, long handover, int order) {
        return jdbc.queryForObject("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', ?, '회의 시간', true) returning id
                """, Long.class, company, handover, order);
    }

    private DraftRun run(ClaimedDraftJob job, DraftAnswer... answers) {
        return new DraftRun(
                job,
                new WrittenDraft("verification", List.of(answers), List.of(aiCall()), List.of(toolCall())));
    }

    private static AiCall aiCall() {
        return new AiCall(
                "c1", "draft", "model", "draft-1", "none", CALLED_AT, 1300, 90, 0, 0,
                new BigDecimal("0.006"), null, 3200, "success", null, "trace");
    }

    private static ToolCall toolCall() {
        return new ToolCall(
                "c1", "verification", "find_evidence", "chunk:1", Map.of("limit", 20), "success", CALLED_AT);
    }
}
