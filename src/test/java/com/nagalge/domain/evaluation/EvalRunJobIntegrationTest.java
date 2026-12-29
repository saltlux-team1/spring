package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import com.nagalge.domain.evaluation.service.EvalAiException;
import com.nagalge.domain.evaluation.service.EvalRunJob;
import com.nagalge.domain.notification.service.MailSender;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/** JOB-10: AI 서버 호출(IAPI-007·009·010)은 가짜로 바꾸고 실행권·문항 처리·상태 전이를 확인한다 */
@SpringBootTest(properties = {
        "nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test",
        "nagalge.eval.answer-retry-wait-ms=0"})
@AutoConfigureMockMvc
class EvalRunJobIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";
    private static final String LANGSMITH = "https://smith.langchain.com/o/x/datasets/y";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired EvalRunJob job;
    @MockitoBean MailSender mail;
    @MockitoBean BetabotAnswers answers;
    @MockitoBean Grading grading;
    @MockitoBean Recording recording;
    private Cookie root;

    @BeforeEach
    void setup() throws Exception {
        root = mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", "root@example.org", "password", "local-test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        jdbc.update("delete from ai_calls where handover_id in (select id from handovers where is_evaluation)");
        jdbc.update("delete from eval_results");
        jdbc.update("delete from eval_runs");
        ArrayNode rows = GoldenSetParserTest.validSet(json);
        String tag = UUID.randomUUID().toString();
        rows.forEach(row -> ((ObjectNode) row).put("question", row.get("question").asString() + " " + tag));
        var file = new MockMultipartFile("file", "golden.json", "application/json", json.writeValueAsBytes(rows));
        mvc.perform(multipart("/api/v1/admin/golden-set").file(file).cookie(root)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated());

        // 기본: 1위 조각이 정답 구간(4101, 120~155)과 겹치고 2위는 위치 없는 승인본 항목, 채점은 4점
        when(answers.answer(any(), any())).thenAnswer(inv -> {
            AnswerRequest req = inv.getArgument(1);
            return new Answer("답: " + req.question(),
                    List.of(new Span("4101", 130, 140), new Span(null, null, null)), List.of(call("answer")));
        });
        when(grading.grade(any(), any())).thenReturn(new Grade(
                List.of(new FactJudgement("required", "사실", "correct")), 4, List.of(call("grade"))));
        when(recording.record(any(), any())).thenReturn(new Recorded(LANGSMITH));
    }

    private static AiCall call(String ref) {
        return new AiCall(ref, "eval", "m", "v1", "none", OffsetDateTime.now(), 10, 5, 0, 0,
                new BigDecimal("0.001"), null, 100, "success", "stop", "trace");
    }

    private long start(String purpose, String mode) throws Exception {
        String body = mvc.perform(post(URL).cookie(root).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json")
                        .content(json.writeValueAsString(Map.of("purpose", purpose, "searchMode", mode))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return Long.parseLong(json.readTree(body).get("run").get("id").asString());
    }

    private Map<String, Object> run(long id) {
        return jdbc.queryForMap("select * from eval_runs where id = ?", id);
    }

    private long count(String where, long runId) {
        return jdbc.queryForObject("select count(*) from eval_results where run_id = ? and " + where, Long.class, runId);
    }

    @Test
    @DisplayName("모든 문항을 답·채점해 저장하고 LangSmith 에 기록한 뒤 completed 로 끝낸다")
    void completes() throws Exception {
        long id = start("dev", "compare");

        assertThat(job.runOnce()).isTrue();
        assertThat(job.runOnce()).isFalse();

        Map<String, Object> run = run(id);
        assertThat(run.get("status")).isEqualTo("completed");
        assertThat(run.get("langsmith_url")).isEqualTo(LANGSMITH);
        assertThat(run.get("finished_at")).isNotNull();
        assertThat(run.get("lease_token")).isNull();
        assertThat(run.get("failure_code")).isNull();
        assertThat(count("result = 'graded' and score = 4 and cost_usd = 0.002", id)).isEqualTo(200);
        Map<String, Object> first = jdbc.queryForMap(
                "select answer, evidence::text ev, fact_judgements::text fj from eval_results where run_id = ? order by id limit 1", id);
        assertThat((String) first.get("answer")).startsWith("답: 질문 0 ");
        assertThat(json.readTree((String) first.get("ev")).get(0).get("doc_id").asString()).isEqualTo("4101");
        assertThat(json.readTree((String) first.get("fj")).get(0).get("verdict").asString()).isEqualTo("correct");
        assertThat(jdbc.queryForObject("""
                select count(*) from ai_calls where handover_id = (select handover_id from eval_runs where id = ?)""",
                Long.class, id)).isEqualTo(400);

        // 방식별 집계와 외부 기록 UUID
        var captor = ArgumentCaptor.forClass(RecordRequest.class);
        verify(recording).record(any(), captor.capture());
        RecordRequest sent = captor.getValue();
        assertThat(sent.recordId()).isEqualTo(run.get("langsmith_record_id"));
        assertThat(sent.items()).hasSize(200);
        // 위치 없는 근거도 저장했다 읽어 순위 자리에 그대로 보낸다
        assertThat(sent.items().getFirst().evidence())
                .containsExactly(new Span("4101", 130, 140), new Span(null, null, null));
        assertThat(sent.modes()).extracting(ModeSummary::searchMode).containsExactly("graph", "vector");
        ModeSummary graph = sent.modes().getFirst();
        assertThat(graph.accuracy()).isEqualTo(0.8);
        assertThat(graph.recallAt5()).isEqualTo(1.0);
        assertThat(graph.precisionAt5()).isEqualTo(0.2);
        assertThat(graph.mrr()).isEqualTo(1.0);
        assertThat(graph.gradedCount()).isEqualTo(100);
        assertThat(graph.costUsd()).isEqualByComparingTo("0.2");
        verify(answers, times(200)).answer(any(), any());
    }

    @Test
    @DisplayName("문항 오류는 그 행만 error, 답 호출은 총 2회까지 다시 부른다")
    void questionErrors() throws Exception {
        Set<String> failedOnce = new HashSet<>();
        // 앞에서 건 thenAnswer 가 다시 불리지 않게 doAnswer 로 바꿔 건다
        doAnswer(inv -> {
            AnswerRequest req = inv.getArgument(1);
            if (req.question().startsWith("질문 1 ") && failedOnce.add(req.question())) {
                throw new EvalAiException("AI_TIMEOUT", false, true, "test");
            }
            if (req.question().startsWith("질문 2 ")) throw new EvalAiException("AI_UNAVAILABLE", false, true, "test");
            return new Answer("답", List.of(), List.of());
        }).when(answers).answer(any(), any());
        doAnswer(inv -> {
            GradeRequest req = inv.getArgument(1);
            if (req.question().startsWith("질문 0 ")) throw new EvalAiException("AI_OUTPUT_INVALID", false, true, "test");
            return new Grade(List.of(), 3, List.of());
        }).when(grading).grade(any(), any());
        long id = start("dev", "graph");

        job.runOnce();

        assertThat(run(id).get("status")).isEqualTo("completed");
        assertThat(count("result = 'graded'", id)).isEqualTo(98);
        assertThat(count("result = 'error'", id)).isEqualTo(2);
        // 채점 실패 문항은 받은 답을 남긴다
        assertThat(jdbc.queryForObject("""
                select answer from eval_results where run_id = ? and question like '질문 0 %'""", String.class, id))
                .isEqualTo("답");
        verify(answers, times(2)).answer(any(), argThat(r -> r.question().startsWith("질문 1 ")));
        verify(answers, times(2)).answer(any(), argThat(r -> r.question().startsWith("질문 2 ")));

        var captor = ArgumentCaptor.forClass(RecordRequest.class);
        verify(recording).record(any(), captor.capture());
        ModeSummary graph = captor.getValue().modes().getFirst();
        assertThat(graph.errorCount()).isEqualTo(2);
        assertThat(graph.recallAt5()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("인증·설정·미연결 오류면 남은 문항을 대기로 둔 채 failed 로 끝낸다")
    void fatalFails() throws Exception {
        doThrow(EvalAiException.notConnected("IAPI-007")).when(answers).answer(any(), any());
        long id = start("dev", "graph");

        job.runOnce();

        Map<String, Object> run = run(id);
        assertThat(run.get("status")).isEqualTo("failed");
        assertThat(run.get("failure_code")).isEqualTo("AI_PROVIDER_UNCONFIGURED");
        assertThat(run.get("finished_at")).isNotNull();
        assertThat(count("result = 'pending'", id)).isEqualTo(100);
        verify(answers, times(1)).answer(any(), any());
        verifyNoInteractions(recording);
        // 끝난 실행은 다시 잡지 않고, 새 평가를 시작할 수 있다
        assertThat(job.runOnce()).isFalse();
        start("dev", "graph");
    }

    @Test
    @DisplayName("LangSmith 기록만 실패하면 record_failed, 외부 기록 UUID 는 남긴다")
    void recordFails() throws Exception {
        doThrow(new EvalAiException("LANGSMITH_UNAVAILABLE", false, true, "test")).when(recording).record(any(), any());
        long id = start("dev", "graph");

        job.runOnce();

        Map<String, Object> run = run(id);
        assertThat(run.get("status")).isEqualTo("record_failed");
        assertThat(run.get("failure_code")).isEqualTo("LANGSMITH_UNAVAILABLE");
        assertThat(run.get("langsmith_record_id")).isNotNull();
        assertThat(run.get("langsmith_url")).isNull();
        assertThat(count("result = 'graded'", id)).isEqualTo(100);
    }

    @Test
    @DisplayName("다른 작업자가 실행권을 잡고 있으면 건너뛰고, 만료되면 대기 문항부터 이어 간다")
    void resumesAfterLeaseExpires() throws Exception {
        long id = start("dev", "graph");
        jdbc.update("""
                update eval_results set result = 'graded', score = 3
                where id in (select id from eval_results where run_id = ? order by id limit 30)""", id);
        jdbc.update("update eval_runs set lease_token = gen_random_uuid(), lease_expires_at = now() + interval '1 hour' where id = ?", id);

        assertThat(job.runOnce()).isFalse();
        verifyNoInteractions(answers);

        jdbc.update("update eval_runs set lease_expires_at = now() - interval '1 second' where id = ?", id);
        assertThat(job.runOnce()).isTrue();

        assertThat(run(id).get("status")).isEqualTo("completed");
        verify(answers, times(70)).answer(any(), any());
        assertThat(count("score = 3", id)).isEqualTo(30);
        assertThat(count("score = 4", id)).isEqualTo(70);
    }
}
