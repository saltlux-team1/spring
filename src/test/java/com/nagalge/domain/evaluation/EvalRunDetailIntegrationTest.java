package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.notification.service.MailSender;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** API-058 평가 결과 보기: 검색 지표, 실패 사례, 권한 */
@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class EvalRunDetailIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    private Cookie root;
    private long handover;

    @BeforeEach
    void setup() throws Exception {
        root = login("root@example.org", "local-test");
        jdbc.update("delete from eval_results");
        jdbc.update("delete from eval_runs");
        List<Long> found = jdbc.queryForList("select id from handovers where is_evaluation", Long.class);
        handover = found.isEmpty()
                ? jdbc.queryForObject("""
                        with c as (insert into companies (name, request_key)
                                   values ('평가 전용', gen_random_uuid()) returning id)
                        insert into handovers (company_id, request_key, status, material_status, is_evaluation)
                        select id, gen_random_uuid(), 'drafting', 'collecting', true from c returning id
                        """, Long.class)
                : found.getFirst();
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long run(String mode, String status, String startedAt, String failureCode, String url) {
        return jdbc.queryForObject("""
                insert into eval_runs (handover_id, purpose, search_mode, status, failure_code, langsmith_url,
                                       started_by, started_at, finished_at)
                select ?, 'test', ?, ?, ?, ?, id, ?::timestamptz,
                       case when ? = 'running' then null else ?::timestamptz + interval '12 minutes' end
                from members where email = 'root@example.org' returning id
                """, Long.class, handover, mode, status, failureCode, url, startedAt, status, startedAt);
    }

    private void result(long runId, String mode, String question, String result, Integer score, String judgements,
                        String evidence) {
        jdbc.update("""
                insert into eval_results (run_id, search_mode, question, expected_answer, answer, required_facts,
                    optional_facts, evidence_spans, evidence, result, score, fact_judgements, cost_usd)
                values (?, ?, ?, '매월 마지막 영업일 오후 6시', '매월 말일', '["매월 마지막 영업일", "오후 6시"]', '[]',
                    '[{"doc_id": "4101", "start_char": 120, "end_char": 155}]', ?::jsonb, ?, ?, ?::jsonb, 0.1)""",
                runId, mode, question, evidence, result, score, judgements);
    }

    @Test
    @DisplayName("방식별 정확도·검색 지표와 1~4점·오류 문항을 저장된 값으로 준다")
    void detail() throws Exception {
        long id = run("compare", "record_failed", "2026-12-14T01:00:00Z", "LANGSMITH_UNAVAILABLE", null);
        String hit = "[{\"doc_id\": \"4101\", \"start_char\": 120, \"end_char\": 150}]";
        String missThenHit = "[{\"doc_id\": \"4101\", \"start_char\": 20, \"end_char\": 90},"
                + "{\"doc_id\": \"4101\", \"start_char\": 130, \"end_char\": 180}]";
        String correct = "[{\"kind\": \"required\", \"fact\": \"매월 마지막 영업일\", \"verdict\": \"correct\"},"
                + "{\"kind\": \"required\", \"fact\": \"오후 6시\", \"verdict\": \"correct\"}]";
        String wrong = "[{\"kind\": \"required\", \"fact\": \"매월 마지막 영업일\", \"verdict\": \"wrong\"},"
                + "{\"kind\": \"required\", \"fact\": \"오후 6시\", \"verdict\": \"missing\"}]";
        result(id, "graph", "q1", "graded", 5, correct, hit);
        result(id, "vector", "q1", "graded", 2, wrong, missThenHit);
        result(id, "graph", "q2", "error", null, null, "[]");
        result(id, "vector", "q2", "graded", 5, correct, hit);
        // 다른 실행의 실패 사례는 섞이지 않는다
        long other = run("graph", "failed", "2026-12-13T01:00:00Z", "AI_PROVIDER_UNCONFIGURED", null);
        result(other, "graph", "q9", "graded", 1, wrong, "[]");

        mvc.perform(get(URL + "/" + id).cookie(root)).andExpect(status().isOk())
                .andExpect(jsonPath("$.run.id").value(Long.toString(id)))
                .andExpect(jsonPath("$.run.status").value("record_failed"))
                .andExpect(jsonPath("$.run.failureCode").value("LANGSMITH_UNAVAILABLE"))
                .andExpect(jsonPath("$.run.progress.done").value(2))
                .andExpect(jsonPath("$.run.accuracy.graph").value(1.0))
                .andExpect(jsonPath("$.run.accuracy.vector").value(0.7))
                .andExpect(jsonPath("$.run.errorCount").value(1))
                .andExpect(jsonPath("$.retrieval.graph.recallAt5").value(1.0))
                .andExpect(jsonPath("$.retrieval.graph.precisionAt5").value(0.2))
                .andExpect(jsonPath("$.retrieval.graph.mrr").value(1.0))
                .andExpect(jsonPath("$.retrieval.vector.mrr").value(0.75))
                .andExpect(jsonPath("$.failures.length()").value(2))
                .andExpect(jsonPath("$.failures[0].searchMode").value("vector"))
                .andExpect(jsonPath("$.failures[0].question").value("q1"))
                .andExpect(jsonPath("$.failures[0].expectedAnswer").value("매월 마지막 영업일 오후 6시"))
                .andExpect(jsonPath("$.failures[0].answer").value("매월 말일"))
                .andExpect(jsonPath("$.failures[0].result").value("graded"))
                .andExpect(jsonPath("$.failures[0].requiredFacts[1]").value("오후 6시"))
                .andExpect(jsonPath("$.failures[0].optionalFacts").isEmpty())
                .andExpect(jsonPath("$.failures[0].evidence_spans[0].doc_id").value("4101"))
                .andExpect(jsonPath("$.failures[0].evidence_spans[0].start_char").value(120))
                .andExpect(jsonPath("$.failures[0].evidence[0].end_char").value(90))
                .andExpect(jsonPath("$.failures[0].evidence[1].start_char").value(130))
                .andExpect(jsonPath("$.failures[0].factVerdicts.required[0]").value("wrong"))
                .andExpect(jsonPath("$.failures[0].factVerdicts.required[1]").value("missing"))
                .andExpect(jsonPath("$.failures[0].factVerdicts.optional").isEmpty())
                .andExpect(jsonPath("$.failures[0].score").value(2))
                .andExpect(jsonPath("$.failures[1].question").value("q2"))
                .andExpect(jsonPath("$.failures[1].result").value("error"))
                .andExpect(jsonPath("$.failures[1].factVerdicts").value((Object) null))
                .andExpect(jsonPath("$.failures[1].score").value((Object) null));
    }

    @Test
    @DisplayName("없는 실행이거나 ID 형식이 틀리면 404")
    void notFound() throws Exception {
        for (String runId : List.of("999999999", "abc", "0", "-1", "01")) {
            mvc.perform(get(URL + "/" + runId).cookie(root)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        }
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403")
    void guards() throws Exception {
        mvc.perform(get(URL + "/1")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"));

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        mvc.perform(get(URL + "/1").cookie(login(email, "test"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("FORBIDDEN"));
    }
}
