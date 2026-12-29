package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.notification.service.MailSender;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.*;

@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class EvalRunIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired JdbcTemplate jdbc;
    @Autowired EvalResultRepository results;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean MailSender mail;
    private Cookie root;

    @BeforeEach
    void setup() throws Exception {
        root = login("root@example.org", "local-test");
        // 진행 중인 평가는 하나뿐이라 테스트마다 비운다
        jdbc.update("delete from eval_results");
        jdbc.update("delete from eval_runs");
        ArrayNode rows = GoldenSetParserTest.validSet(json);
        String tag = UUID.randomUUID().toString();
        rows.forEach(row -> ((ObjectNode) row).put("question", row.get("question").asString() + " " + tag));
        var file = new MockMultipartFile("file", "golden.json", "application/json", json.writeValueAsBytes(rows));
        mvc.perform(multipart("/api/v1/admin/golden-set").file(file).cookie(root)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated());
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private ResultActions start(Cookie session, UUID key, Object body) throws Exception {
        var req = post(URL).contentType("application/json").content(json.writeValueAsString(body));
        if (session != null) req.cookie(session);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private static Map<String, String> body(String purpose, String searchMode) {
        Map<String, String> body = new HashMap<>();
        body.put("purpose", purpose);
        body.put("searchMode", searchMode);
        return body;
    }

    @Test
    @DisplayName("비교 실행이면 202와 진행 중 실행을 주고, 문항×방식마다 대기 결과 행을 고정해 저장한다")
    void startCompare() throws Exception {
        String id = json.readTree(start(root, UUID.randomUUID(), body("test", "compare"))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.run.purpose").value("test"))
                        .andExpect(jsonPath("$.run.searchMode").value("compare"))
                        .andExpect(jsonPath("$.run.status").value("running"))
                        .andExpect(jsonPath("$.run.finishedAt").doesNotExist())
                        .andExpect(jsonPath("$.run.progress.done").value(0))
                        .andExpect(jsonPath("$.run.progress.total").value(300))
                        .andExpect(jsonPath("$.run.accuracy.graph").doesNotExist())
                        .andExpect(jsonPath("$.run.accuracy.vector").doesNotExist())
                        .andExpect(jsonPath("$.run.errorCount").value(0))
                        .andExpect(jsonPath("$.run.costUsd.graph").value(0.0))
                        .andExpect(jsonPath("$.run.costUsd.vector").value(0.0))
                        .andExpect(jsonPath("$.run.langsmithUrl").doesNotExist())
                        .andExpect(jsonPath("$.run.failureCode").doesNotExist())
                        .andReturn().getResponse().getContentAsString())
                .get("run").get("id").asString();

        long runId = Long.parseLong(id);
        assertThat(jdbc.queryForObject(
                "select count(*) from eval_results where run_id = ? and result = 'pending'", Long.class, runId))
                .isEqualTo(600L);
        assertThat(jdbc.queryForList(
                "select search_mode, count(*) from eval_results where run_id = ? group by search_mode order by 1",
                runId)).extracting(r -> r.get("search_mode") + ":" + r.get("count"))
                .containsExactly("graph:300", "vector:300");
        // 정답 구간·사실을 골든셋에서 복사해 고정한다
        Map<String, Object> first = jdbc.queryForMap("""
                select r.evidence_spans::text spans, r.required_facts::text facts, r.evidence::text evidence,
                       r.golden_question_id = g.id same
                from eval_results r join golden_questions g on g.question = r.question
                where r.run_id = ? order by r.id limit 1""", runId);
        assertThat(first.get("spans")).asString().contains("\"doc_id\": \"4101\"");
        assertThat(first.get("facts")).asString().startsWith("[\"사실 ");
        assertThat(first.get("evidence")).isEqualTo("[]");
        assertThat(first.get("same")).isEqualTo(true);
        // 평가 전용 건에서 실행한다
        assertThat(jdbc.queryForObject("""
                select h.is_evaluation from eval_runs r join handovers h on h.id = r.handover_id
                where r.id = ?""", Boolean.class, runId)).isTrue();
    }

    @Test
    @DisplayName("그래프만 실행하면 그래프 결과 행만 만들고 벡터 칸은 null 이다")
    void startGraph() throws Exception {
        start(root, UUID.randomUUID(), body("dev", "graph"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.run.progress.total").value(100))
                .andExpect(jsonPath("$.run.costUsd.graph").value(0.0))
                .andExpect(jsonPath("$.run.costUsd.vector").doesNotExist());
        assertThat(jdbc.queryForObject("select count(*) from eval_results where search_mode = 'graph'", Long.class))
                .isEqualTo(100L);
        assertThat(jdbc.queryForObject("select count(*) from eval_results where search_mode = 'vector'", Long.class))
                .isZero();
    }

    @Test
    @DisplayName("다른 평가가 진행 중이면 409 EVAL_RUNNING, 평가 전용 건은 하나만 쓴다")
    void running() throws Exception {
        start(root, UUID.randomUUID(), body("dev", "graph")).andExpect(status().isAccepted());
        start(root, UUID.randomUUID(), body("test", "compare"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("EVAL_RUNNING"));

        jdbc.update("update eval_runs set status = 'failed', finished_at = now()");
        start(root, UUID.randomUUID(), body("test", "graph")).andExpect(status().isAccepted());
        assertThat(jdbc.queryForObject("select count(distinct handover_id) from eval_runs", Long.class))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("select count(*) from handovers where is_evaluation", Long.class))
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("같은 키·같은 입력이면 같은 실행을 주고, 같은 키·다른 입력이면 409")
    void idempotency() throws Exception {
        UUID key = UUID.randomUUID();
        String first = start(root, key, body("dev", "graph")).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String again = start(root, key, body("dev", "graph")).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(again)).isEqualTo(json.readTree(first));
        assertThat(jdbc.queryForObject("select count(*) from eval_runs", Long.class)).isEqualTo(1L);

        start(root, key, body("dev", "compare"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("IDEMPOTENCY_CONFLICT"));

        // 요청 기록(24시간)이 지워져도 같은 키로 실행을 또 만들지 않는다
        jdbc.update("delete from request_replays where api = 'eval-run'");
        start(root, key, body("dev", "graph"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.run.id").value(json.readTree(first).get("run").get("id").asString()));
        assertThat(jdbc.queryForObject("select count(*) from eval_runs", Long.class)).isEqualTo(1L);
    }

    @Test
    @DisplayName("한 용도라도 사실 등록이 끝난 문항이 기준보다 적으면 422 GOLDEN_SET_SHORT, 아무것도 만들지 않는다")
    void goldenSetShort() throws Exception {
        // 고르지 않은 용도(test)가 모자라도 막는다
        jdbc.update("update golden_questions set required_facts = null "
                + "where id = (select min(id) from golden_questions where purpose = 'test')");
        start(root, UUID.randomUUID(), body("dev", "graph"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("GOLDEN_SET_SHORT"));
        assertThat(jdbc.queryForObject("select count(*) from eval_runs", Long.class)).isZero();
    }

    @Test
    @DisplayName("결과를 저장하는 사이 골든셋 문항이 지워져도 결과를 저장하고, 고정한 내용은 남긴다")
    void questionDeletedWhileSaving() throws Exception {
        start(root, UUID.randomUUID(), body("dev", "graph")).andExpect(status().isAccepted());
        long resultId = jdbc.queryForObject("select min(id) from eval_results", Long.class);
        var saving = new TransactionTemplate(transactions);
        var deleting = new TransactionTemplate(transactions);
        deleting.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        saving.executeWithoutResult(s -> {
            EvalResult row = results.findById(resultId).orElseThrow();
            deleting.executeWithoutResult(d -> jdbc.update("delete from golden_questions where id = "
                    + "(select golden_question_id from eval_results where id = ?)", resultId));
            row.markError("답", "[]", BigDecimal.ZERO);
        });

        Map<String, Object> saved = jdbc.queryForMap(
                "select golden_question_id, result, question from eval_results where id = ?", resultId);
        assertThat(saved.get("golden_question_id")).isNull();
        assertThat(saved.get("result")).isEqualTo("error");
        assertThat(saved.get("question")).asString().startsWith("질문 0 ");
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403, 키가 없거나 값이 틀리면 422")
    void guards() throws Exception {
        start(null, UUID.randomUUID(), body("dev", "graph")).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        start(login(email, "test"), UUID.randomUUID(), body("dev", "graph")).andExpect(status().isForbidden());

        start(root, null, body("dev", "graph")).andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
        start(root, UUID.randomUUID(), body("prod", "graph")).andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("purpose"))
                .andExpect(jsonPath("$.errors[0].reason").value("invalid_format"));
        start(root, UUID.randomUUID(), body("dev", null)).andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("searchMode"))
                .andExpect(jsonPath("$.errors[0].reason").value("required"));
        assertThat(jdbc.queryForObject("select count(*) from eval_runs", Long.class)).isZero();
    }
}
