package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import com.nagalge.domain.evaluation.service.EvalAiException;
import com.nagalge.domain.evaluation.service.EvalRecordRetryJob;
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

/**
 * JOB-11: JOB-10 으로 record_failed 실행을 만들고 API-056 접수(record_retry_pending)를 DB 로 흉내 낸 뒤
 * 같은 외부 기록 UUID·같은 결과로 기록만 다시 하는지 확인한다. AI 서버 호출은 가짜.
 */
@SpringBootTest(properties = {
        "nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test",
        "nagalge.eval.answer-retry-wait-ms=0", "nagalge.eval.record-retry-wait-ms=0",
        // 예약 작업이 테스트 중간에 실행을 잡지 않게
        "nagalge.eval.interval=3600000"})
@AutoConfigureMockMvc
class EvalRecordRetryJobIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";
    private static final String LANGSMITH = "https://smith.langchain.com/o/x/r/1";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired EvalRunJob runJob;
    @Autowired EvalRecordRetryJob job;
    @MockitoBean MailSender mail;
    @MockitoBean BetabotAnswers answers;
    @MockitoBean Grading grading;
    @MockitoBean Recording recording;
    private Cookie root;
    private long id;
    private RecordRequest firstRequest;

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

        when(answers.answer(any(), any())).thenAnswer(inv -> {
            AnswerRequest req = inv.getArgument(1);
            return new Answer("답: " + req.question(), List.of(new Span("4101", 130, 140)), List.of());
        });
        when(grading.grade(any(), any())).thenReturn(new Grade(
                List.of(new FactJudgement("required", "사실", "correct")), 4, List.of(call())));

        // JOB-10: 채점까지 끝내고 기록만 실패 → record_failed
        doThrow(new EvalAiException("LANGSMITH_UNAVAILABLE", false, true, "test")).when(recording).record(any(), any());
        id = start();
        runJob.runOnce();
        assertThat(run().get("status")).isEqualTo("record_failed");
        var captor = ArgumentCaptor.forClass(RecordRequest.class);
        verify(recording).record(any(), captor.capture());
        firstRequest = captor.getValue();
        clearInvocations(answers, grading, recording);
        reset(recording);
    }

    private static AiCall call() {
        return new AiCall("grade", "eval", "m", "v1", "none", OffsetDateTime.now(), 10, 5, 0, 0,
                new BigDecimal("0.001"), null, 100, "success", "stop", "trace");
    }

    private long start() throws Exception {
        String body = mvc.perform(post(URL).cookie(root).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json")
                        .content(json.writeValueAsString(Map.of("purpose", "test", "searchMode", "compare"))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return Long.parseLong(json.readTree(body).get("run").get("id").asString());
    }

    private Map<String, Object> run() {
        return jdbc.queryForMap("select * from eval_runs where id = ?", id);
    }

    /** API-056 접수를 흉내 낸다 */
    private void accept() {
        jdbc.update("update eval_runs set record_retry_pending = true where id = ?", id);
    }

    private String resultsSnapshot() {
        return jdbc.queryForObject("""
                select string_agg(concat_ws('|', id, result, score, answer, evidence::text, fact_judgements::text,
                       cost_usd), ',' order by id) from eval_results where run_id = ?""", String.class, id);
    }

    @Test
    @DisplayName("같은 외부 기록 UUID·같은 결과로 기록만 다시 해 completed 로 바꾸고, 답·채점은 다시 하지 않는다")
    void retries() {
        when(recording.record(any(), any())).thenReturn(new Recorded(LANGSMITH));
        Object finishedAt = run().get("finished_at");
        String before = resultsSnapshot();
        accept();

        assertThat(job.runOnce()).isTrue();
        assertThat(job.runOnce()).isFalse();

        Map<String, Object> run = run();
        assertThat(run.get("status")).isEqualTo("completed");
        assertThat(run.get("langsmith_url")).isEqualTo(LANGSMITH);
        assertThat(run.get("failure_code")).isNull();
        assertThat(run.get("record_retry_pending")).isEqualTo(false);
        assertThat(run.get("lease_token")).isNull();
        assertThat(run.get("finished_at")).isEqualTo(finishedAt);
        assertThat(resultsSnapshot()).isEqualTo(before);

        var captor = ArgumentCaptor.forClass(RecordRequest.class);
        verify(recording).record(any(), captor.capture());
        assertThat(captor.getValue()).isEqualTo(firstRequest);
        assertThat(captor.getValue().recordId()).isEqualTo(run.get("langsmith_record_id"));
        verifyNoInteractions(answers, grading);
    }

    @Test
    @DisplayName("다시 해도 실패하면 총 2회 부른 뒤 record_failed 를 유지하고 실패 코드만 바꾼다")
    void failsAgain() {
        when(recording.record(any(), any())).thenThrow(new EvalAiException("LANGSMITH_TIMEOUT", false, true, "test"));
        accept();

        assertThat(job.runOnce()).isTrue();

        Map<String, Object> run = run();
        assertThat(run.get("status")).isEqualTo("record_failed");
        assertThat(run.get("failure_code")).isEqualTo("LANGSMITH_TIMEOUT");
        assertThat(run.get("record_retry_pending")).isEqualTo(false);
        assertThat(run.get("lease_token")).isNull();
        assertThat(run.get("langsmith_url")).isNull();
        verify(recording, times(2)).record(any(), any());
        // 접수가 끝났으므로 다시 잡지 않는다. API-056 으로 다시 접수하면 또 한다
        assertThat(job.runOnce()).isFalse();
        accept();
        assertThat(job.runOnce()).isTrue();
        verify(recording, times(4)).record(any(), any());
    }

    @Test
    @DisplayName("재시도해도 같은 오류(충돌)는 한 번만 부르고 끝낸다")
    void notRetryable() {
        when(recording.record(any(), any()))
                .thenThrow(new EvalAiException("IDEMPOTENCY_CONFLICT", false, false, "test"));
        accept();

        job.runOnce();

        assertThat(run().get("failure_code")).isEqualTo("IDEMPOTENCY_CONFLICT");
        verify(recording, times(1)).record(any(), any());
    }

    @Test
    @DisplayName("접수 없는 실행은 잡지 않고, 다른 작업자가 잡고 있으면 건너뛰다가 실행권이 만료되면 이어 한다")
    void claimsOnlyAcceptedAndExpired() {
        when(recording.record(any(), any())).thenReturn(new Recorded(LANGSMITH));

        assertThat(job.runOnce()).isFalse();

        accept();
        jdbc.update("""
                update eval_runs set lease_token = gen_random_uuid(), lease_expires_at = now() + interval '1 hour'
                where id = ?""", id);
        assertThat(job.runOnce()).isFalse();
        verifyNoInteractions(recording);

        jdbc.update("update eval_runs set lease_expires_at = now() - interval '1 second' where id = ?", id);
        assertThat(job.runOnce()).isTrue();
        assertThat(run().get("status")).isEqualTo("completed");
        // JOB-10 은 기록 실패 실행을 잡지 않는다
        assertThat(runJob.runOnce()).isFalse();
    }
}
