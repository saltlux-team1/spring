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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class GoldenQuestionDeleteIntegrationTest {
    private static final String URL = "/api/v1/admin/golden-questions";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    private Cookie root;

    @BeforeEach
    void setup() throws Exception {
        root = login("root@example.org", "local-test");
        jdbc.update("delete from eval_results");
        jdbc.update("delete from eval_runs");
        upload();
    }

    private void upload() throws Exception {
        var file = new MockMultipartFile("file", "golden.json", "application/json",
                json.writeValueAsBytes(GoldenSetParserTest.validSet(json)));
        mvc.perform(multipart("/api/v1/admin/golden-set").file(file).cookie(root)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated());
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private ResultActions remove(Cookie session, String id) throws Exception {
        var req = delete(URL + "/" + id);
        if (session != null) req.cookie(session);
        return mvc.perform(req);
    }

    private ResultActions startRun() throws Exception {
        return mvc.perform(post("/api/v1/admin/eval-runs").cookie(root)
                .header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content("{\"purpose\":\"dev\",\"searchMode\":\"graph\"}"));
    }

    private long firstId(String purpose) {
        return jdbc.queryForObject("select min(id) from golden_questions where purpose = ?", Long.class, purpose);
    }

    private long count() {
        return jdbc.queryForObject("select count(*) from golden_questions", Long.class);
    }

    @Test
    @DisplayName("그 문항만 지우고 본문 없이 204 를 준다. 이미 없는 문항도 204")
    void deleteAndRepeat() throws Exception {
        long id = firstId("test");

        remove(root, String.valueOf(id)).andExpect(status().isNoContent()).andExpect(content().string(""));

        mvc.perform(get(URL).cookie(root))
                .andExpect(jsonPath("$.devCount").value(100))
                .andExpect(jsonPath("$.testCount").value(299));
        assertThat(jdbc.queryForObject("select count(*) from golden_questions where id = ?", Long.class, id)).isZero();

        remove(root, String.valueOf(id)).andExpect(status().isNoContent());
        remove(root, "9999999999").andExpect(status().isNoContent());
        assertThat(count()).isEqualTo(399L);
    }

    @Test
    @DisplayName("평가 결과는 문항 번호만 비고 고정한 내용·검색 조각 위치·판정·점수를 그대로 둔다")
    void keepsEvalResults() throws Exception {
        startRun().andExpect(status().isAccepted());
        long id = firstId("dev");
        long resultId = jdbc.queryForObject(
                "select id from eval_results where golden_question_id = ?", Long.class, id);
        jdbc.update("""
                update eval_results set result = 'graded', score = 4, answer = '답',
                    evidence = '[{"doc_id": "4101", "start_char": 130, "end_char": 140}]',
                    fact_judgements = '[{"fact": "사실 0", "result": "correct"}]'
                where id = ?""", resultId);
        String kept = "select (to_jsonb(r) - 'golden_question_id')::text from eval_results r where id = ?";
        String before = jdbc.queryForObject(kept, String.class, resultId);

        remove(root, String.valueOf(id)).andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject(kept, String.class, resultId)).isEqualTo(before);
        assertThat(jdbc.queryForObject(
                "select golden_question_id from eval_results where id = ?", Long.class, resultId)).isNull();
        assertThat(jdbc.queryForObject("select count(*) from eval_results", Long.class)).isEqualTo(100L);
    }

    @Test
    @DisplayName("한 용도라도 모자라면 평가를 실행할 수 없고, 전체 파일을 다시 올리면 실행할 수 있다")
    void blocksEvalUntilReplaced() throws Exception {
        remove(root, String.valueOf(firstId("test"))).andExpect(status().isNoContent());

        startRun().andExpect(status().is(422)).andExpect(jsonPath("$.businessCode").value("GOLDEN_SET_SHORT"));

        upload();
        startRun().andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403, ID 형식이 틀리면 404. 아무것도 지우지 않는다")
    void guards() throws Exception {
        String id = String.valueOf(firstId("dev"));
        remove(null, id).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        remove(login(email, "test"), id).andExpect(status().isForbidden());

        for (String bad : List.of("abc", "0", "-1", "0" + id)) {
            remove(root, bad).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        }
        assertThat(count()).isEqualTo(400L);
    }
}
