package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.evaluation.dto.EvalAiDto.RecordRequest;
import com.nagalge.domain.evaluation.dto.EvalAiDto.Recorded;
import com.nagalge.domain.evaluation.service.EvalAiClients.Recording;
import com.nagalge.domain.evaluation.service.EvalRecordRetryJob;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.MockMvc;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

/** API-056 LangSmith 기록 다시 시도: 접수 조건·멱등·권한, 그리고 접수 → JOB-11 → completed */
@SpringBootTest(properties = {
        "nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test",
        "nagalge.eval.record-retry-wait-ms=0",
        // 예약 작업이 테스트 중간에 실행을 잡지 않게
        "nagalge.eval.interval=3600000"})
@AutoConfigureMockMvc
class EvalRecordRetryIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";
    private static final String LANGSMITH = "https://smith.langchain.com/o/x/r/1";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired JdbcTemplate jdbc;
    @Autowired EvalRecordRetryJob job;
    @MockitoBean MailSender mail;
    @MockitoBean Recording recording;
    private Cookie root;
    private long id;
    private UUID recordId;

    @BeforeEach
    void setup() throws Exception {
        root = login("root@example.org", "local-test");
        jdbc.update("delete from eval_results");
        jdbc.update("delete from eval_runs");
        ArrayNode rows = GoldenSetParserTest.validSet(json);
        String tag = UUID.randomUUID().toString();
        rows.forEach(row -> ((ObjectNode) row).put("question", row.get("question").asString() + " " + tag));
        var file = new MockMultipartFile("file", "golden.json", "application/json", json.writeValueAsBytes(rows));
        mvc.perform(multipart("/api/v1/admin/golden-set").file(file).cookie(root)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated());

        // API-055 로 실행을 만들고, JOB-10 이 채점까지 끝낸 뒤 기록만 실패한 상태로 둔다
        String body = mvc.perform(post(URL).cookie(root).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json")
                        .content(json.writeValueAsString(Map.of("purpose", "dev", "searchMode", "graph"))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        id = Long.parseLong(json.readTree(body).get("run").get("id").asString());
        recordId = UUID.randomUUID();
        jdbc.update("update eval_results set result = 'graded', score = 4 where run_id = ?", id);
        jdbc.update("""
                update eval_runs set status = 'record_failed', failure_code = 'LANGSMITH_UNAVAILABLE',
                    finished_at = now(), langsmith_record_id = ? where id = ?""", recordId, id);
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private ResultActions retry(Cookie session, Object runId, UUID key) throws Exception {
        var req = post(URL + "/" + runId + "/record-retry");
        if (session != null) req.cookie(session);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private Map<String, Object> run() {
        return jdbc.queryForMap("select * from eval_runs where id = ?", id);
    }

    private int keys() {
        return jdbc.queryForObject("select cardinality(record_retry_keys) from eval_runs where id = ?",
                Integer.class, id);
    }

    @Test
    @DisplayName("기록 실패 실행이면 접수하고 202, 상태는 record_failed 그대로 준다")
    void accepts() throws Exception {
        retry(root, id, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.run.id").value(Long.toString(id)))
                .andExpect(jsonPath("$.run.status").value("record_failed"))
                .andExpect(jsonPath("$.run.failureCode").value("LANGSMITH_UNAVAILABLE"))
                .andExpect(jsonPath("$.run.langsmithUrl").doesNotExist())
                .andExpect(jsonPath("$.run.progress.done").value(100))
                .andExpect(jsonPath("$.run.accuracy.graph").value(0.8))
                .andExpect(jsonPath("$.notice").doesNotExist());

        assertThat(run().get("record_retry_pending")).isEqualTo(true);
        assertThat(keys()).isEqualTo(1);
        verifyNoInteractions(recording);
    }

    @Test
    @DisplayName("접수 → JOB-11 이 같은 외부 기록 UUID 로 기록 → completed, 그 뒤 요청은 기존 결과 + notice")
    void acceptedThenRecorded() throws Exception {
        when(recording.record(any(), any())).thenReturn(new Recorded(LANGSMITH));
        retry(root, id, UUID.randomUUID()).andExpect(status().isAccepted());

        assertThat(job.runOnce()).isTrue();

        var captor = ArgumentCaptor.forClass(RecordRequest.class);
        verify(recording).record(any(), captor.capture());
        assertThat(captor.getValue().recordId()).isEqualTo(recordId);
        assertThat(captor.getValue().items()).hasSize(100);
        assertThat(run().get("status")).isEqualTo("completed");

        retry(root, id, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.run.status").value("completed"))
                .andExpect(jsonPath("$.run.langsmithUrl").value(LANGSMITH))
                .andExpect(jsonPath("$.notice").value("already_done"));
        assertThat(job.runOnce()).isFalse();
        verify(recording, times(1)).record(any(), any());
    }

    @Test
    @DisplayName("같은 키면 같은 응답, 다른 키라도 처리 중이면 접수를 하나로 두고, 같은 키·다른 실행이면 409")
    void idempotent() throws Exception {
        UUID key = UUID.randomUUID();
        String first = retry(root, id, key).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String again = retry(root, id, key).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(again)).isEqualTo(json.readTree(first));

        retry(root, id, UUID.randomUUID()).andExpect(status().isAccepted());
        assertThat(run().get("record_retry_pending")).isEqualTo(true);
        when(recording.record(any(), any())).thenReturn(new Recorded(LANGSMITH));
        assertThat(job.runOnce()).isTrue();
        assertThat(job.runOnce()).isFalse();
        verify(recording, times(1)).record(any(), any());

        retry(root, id + 1, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    @DisplayName("요청 기록이 지난 뒤 같은 키로 다시 와도 새로 접수하지 않는다")
    void sameKeyAfterReplayExpired() throws Exception {
        UUID key = UUID.randomUUID();
        retry(root, id, key).andExpect(status().isAccepted());
        // JOB-11 이 다시 실패해 접수가 끝났고, 요청 기록(24시간)도 지남
        jdbc.update("update eval_runs set record_retry_pending = false where id = ?", id);
        jdbc.update("delete from request_replays where request_key = ?", key);

        retry(root, id, key).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.run.status").value("record_failed"));

        assertThat(run().get("record_retry_pending")).isEqualTo(false);
        assertThat(keys()).isEqualTo(1);
    }

    @Test
    @DisplayName("진행 중이거나 실패(failed)한 실행은 409 NOT_RETRYABLE, 없는 실행·틀린 ID 는 404")
    void notRetryable() throws Exception {
        jdbc.update("update eval_runs set status = 'failed', failure_code = 'AI_PROVIDER_UNCONFIGURED' where id = ?", id);
        retry(root, id, UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));

        jdbc.update("update eval_runs set status = 'running', failure_code = null, finished_at = null where id = ?", id);
        retry(root, id, UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));
        assertThat(run().get("record_retry_pending")).isEqualTo(false);

        retry(root, id + 1000, UUID.randomUUID()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        retry(root, "abc", UUID.randomUUID()).andExpect(status().isNotFound());
        retry(root, "0" + id, UUID.randomUUID()).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403, 키가 없으면 422")
    void guards() throws Exception {
        retry(null, id, UUID.randomUUID()).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        retry(login(email, "test"), id, UUID.randomUUID()).andExpect(status().isForbidden());

        retry(root, id, null).andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
        assertThat(run().get("record_retry_pending")).isEqualTo(false);
    }
}
