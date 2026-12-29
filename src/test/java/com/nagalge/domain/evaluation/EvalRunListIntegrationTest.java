package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.evaluation.dto.EvalRunDto.Run;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.evaluation.repository.EvalRunRepository;
import com.nagalge.domain.notification.service.MailSender;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.*;

/** API-057 평가 결과 목록: 최근 순, 방식별 집계, 권한 */
@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class EvalRunListIntegrationTest {
    private static final String URL = "/api/v1/admin/eval-runs";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired EvalRunRepository runs;
    @Autowired EvalResultRepository results;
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

    private void result(long runId, String mode, String question, String result, Integer score, String cost) {
        jdbc.update("""
                insert into eval_results (run_id, search_mode, question, expected_answer, result, score, cost_usd)
                values (?, ?, ?, '답', ?, ?, ?)""", runId, mode, question, result, score, new BigDecimal(cost));
    }

    private JsonNode items() throws Exception {
        return json.readTree(mvc.perform(get(URL).cookie(root)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("items");
    }

    @Test
    @DisplayName("평가가 없으면 빈 목록을 준다")
    void empty() throws Exception {
        mvc.perform(get(URL).cookie(root)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    @DisplayName("최근 실행부터 주고, 시작 시각이 같으면 나중에 만든 실행이 먼저다")
    void recentFirst() throws Exception {
        long middle = run("graph", "failed", "2026-12-14T01:00:00Z", "AI_PROVIDER_UNCONFIGURED", null);
        long oldest = run("graph", "failed", "2026-12-13T01:00:00Z", "AI_PROVIDER_UNCONFIGURED", null);
        long latest = run("graph", "failed", "2026-12-14T01:00:00Z", "AI_PROVIDER_UNCONFIGURED", null);

        List<String> ids = new ArrayList<>();
        items().forEach(i -> ids.add(i.get("id").asString()));
        assertThat(ids).containsExactly(Long.toString(latest), Long.toString(middle), Long.toString(oldest));
    }

    @Test
    @DisplayName("비교 실행은 방식별로 채점한 문항만 평균 내고, 오류·비용·진행은 따로 센다")
    void aggregates() throws Exception {
        long id = run("compare", "running", "2026-12-14T01:00:00Z", null, null);
        result(id, "graph", "q1", "graded", 5, "0.100000");
        result(id, "vector", "q1", "graded", 2, "0.200000");
        result(id, "graph", "q2", "graded", 4, "0.100000");
        result(id, "vector", "q2", "error", null, "0.050000");
        // 한 방식이라도 대기 중이면 끝난 문항으로 세지 않는다
        result(id, "graph", "q3", "error", null, "0.010000");
        result(id, "vector", "q3", "pending", null, "0");
        // 다른 실행의 결과는 섞이지 않는다
        long other = run("graph", "completed", "2026-12-13T01:00:00Z", null, "https://smith.langchain.com/r/1");
        result(other, "graph", "q1", "graded", 1, "9.000000");

        mvc.perform(get(URL).cookie(root)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(Long.toString(id)))
                .andExpect(jsonPath("$.items[0].purpose").value("test"))
                .andExpect(jsonPath("$.items[0].searchMode").value("compare"))
                .andExpect(jsonPath("$.items[0].status").value("running"))
                .andExpect(jsonPath("$.items[0].startedAt").value("2026-12-14T10:00:00+09:00"))
                .andExpect(jsonPath("$.items[0].finishedAt").value((Object) null))
                .andExpect(jsonPath("$.items[0].progress.done").value(2))
                .andExpect(jsonPath("$.items[0].progress.total").value(3))
                .andExpect(jsonPath("$.items[0].accuracy.graph").value(0.9))
                .andExpect(jsonPath("$.items[0].accuracy.vector").value(0.4))
                .andExpect(jsonPath("$.items[0].errorCount").value(2))
                .andExpect(jsonPath("$.items[0].costUsd.graph").value(0.21))
                .andExpect(jsonPath("$.items[0].costUsd.vector").value(0.25))
                .andExpect(jsonPath("$.items[1].status").value("completed"))
                .andExpect(jsonPath("$.items[1].accuracy.graph").value(0.2))
                .andExpect(jsonPath("$.items[1].costUsd.graph").value(9.0))
                .andExpect(jsonPath("$.items[1].langsmithUrl").value("https://smith.langchain.com/r/1"));

        // 결과 행으로 바로 집계하는 API-055·056 과 같은 값이어야 한다
        JsonNode items = items();
        for (long runId : List.of(id, other)) {
            Run direct = Run.of(runs.findById(runId).orElseThrow(), results.findByRunIdOrderByIdAsc(runId));
            assertThat(items.get(runId == id ? 0 : 1)).isEqualTo(json.readTree(json.writeValueAsString(direct)));
        }
    }

    @Test
    @DisplayName("채점한 문항이 없으면 정확도는 null, 그래프만 실행하면 벡터 칸은 null 이다")
    void nothingGraded() throws Exception {
        long id = run("graph", "failed", "2026-12-14T01:00:00Z", "AI_PROVIDER_UNCONFIGURED", null);
        result(id, "graph", "q1", "error", null, "0.010000");
        result(id, "graph", "q2", "pending", null, "0");

        JsonNode item = items().get(0);
        assertThat(item.get("accuracy").get("graph").isNull()).isTrue();
        assertThat(item.get("accuracy").get("vector").isNull()).isTrue();
        assertThat(item.get("costUsd").get("graph").asDouble()).isEqualTo(0.01);
        assertThat(item.get("costUsd").get("vector").isNull()).isTrue();
        assertThat(item.get("errorCount").asInt()).isEqualTo(1);
        assertThat(item.get("progress").get("done").asInt()).isEqualTo(1);
        assertThat(item.get("failureCode").asString()).isEqualTo("AI_PROVIDER_UNCONFIGURED");
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403")
    void guards() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"));

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        mvc.perform(get(URL).cookie(login(email, "test"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("FORBIDDEN"));
    }
}
