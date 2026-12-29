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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class GoldenSetIntegrationTest {
    private static final String URL = "/api/v1/admin/golden-set";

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
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private ResultActions upload(Cookie session, UUID key, ArrayNode rows) throws Exception {
        var file = new MockMultipartFile("file", "golden.json", "application/json", json.writeValueAsBytes(rows));
        var req = multipart(URL).file(file);
        if (session != null) req.cookie(session);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private ArrayNode set(String tag) {
        ArrayNode rows = GoldenSetParserTest.validSet(json);
        rows.forEach(row -> ((ObjectNode) row).put("question", row.get("question").asString() + " " + tag));
        return rows;
    }

    private List<String> stored() {
        return jdbc.queryForList("select question from golden_questions order by id", String.class);
    }

    @Test
    @DisplayName("슈퍼어드민이 올리면 201과 용도별 수를 주고, 다시 올리면 전체를 바꾼다")
    void uploadAndReplace() throws Exception {
        upload(root, UUID.randomUUID(), set("첫"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.devCount").value(100))
                .andExpect(jsonPath("$.testCount").value(300));

        upload(root, UUID.randomUUID(), set("둘")).andExpect(status().isCreated());

        assertThat(stored()).hasSize(400).allMatch(q -> q.endsWith(" 둘"));
        assertThat(jdbc.queryForObject(
                "select optional_facts::text from golden_questions limit 1", String.class)).isEqualTo("[]");
    }

    @Test
    @DisplayName("틀린 문항이 있으면 422 와 문항 번호를 주고 기존 세트를 그대로 둔다")
    void invalidKeepsExisting() throws Exception {
        upload(root, UUID.randomUUID(), set("유지")).andExpect(status().isCreated());
        ArrayNode bad = set("새");
        ((ObjectNode) bad.get(11)).remove("expectedAnswer");
        ((ObjectNode) bad.get(20)).put("question", bad.get(3).get("question").asString());

        upload(root, UUID.randomUUID(), bad)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("GOLDEN_SET_INVALID"))
                .andExpect(jsonPath("$.errors[0].field").value("rows[12].expectedAnswer"))
                .andExpect(jsonPath("$.rowErrors[0].row").value(21))
                .andExpect(jsonPath("$.rowErrors[0].code").value("DUPLICATE_QUESTION"));

        assertThat(stored()).hasSize(400).allMatch(q -> q.endsWith(" 유지"));
    }

    @Test
    @DisplayName("같은 요청 키는 같은 파일이면 첫 응답을, 다른 파일이면 409 를 준다")
    void idempotency() throws Exception {
        UUID key = UUID.randomUUID();
        upload(root, key, set("키")).andExpect(status().isCreated());
        jdbc.update("delete from golden_questions");

        upload(root, key, set("키")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.devCount").value(100));
        assertThat(stored()).isEmpty();

        upload(root, key, set("다른")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403, 키·파일이 없으면 422")
    void guards() throws Exception {
        upload(null, UUID.randomUUID(), set("x")).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        upload(login(email, "test"), UUID.randomUUID(), set("x")).andExpect(status().isForbidden());

        upload(root, null, set("x")).andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
        mvc.perform(multipart(URL).cookie(root).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("file"));
    }

    @Test
    @DisplayName("5MB를 넘는 파일은 422로 막고 기존 세트를 그대로 둔다")
    void rejectsTooLargeFile() throws Exception {
        upload(root, UUID.randomUUID(), set("한도")).andExpect(status().isCreated());
        // 내용은 올바르고 크기만 넘게, JSON 뒤를 공백으로 채운다
        byte[] tooLarge = Arrays.copyOf(json.writeValueAsBytes(set("큰")), 5 * 1024 * 1024 + 1);
        Arrays.fill(tooLarge, json.writeValueAsBytes(set("큰")).length, tooLarge.length, (byte) ' ');
        var file = new MockMultipartFile("file", "golden.json", "application/json", tooLarge);

        mvc.perform(multipart(URL).file(file).cookie(root).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"));

        assertThat(stored()).hasSize(400).allMatch(question -> question.endsWith(" 한도"));
    }

    private ResultActions list(Cookie session, String purpose) throws Exception {
        var req = get("/api/v1/admin/golden-questions");
        if (session != null) req.cookie(session);
        if (purpose != null) req.param("purpose", purpose);
        return mvc.perform(req);
    }

    @Test
    @DisplayName("API-052 전체를 보면 용도별 수와 400문항을 올린 순서대로 준다")
    void listAll() throws Exception {
        upload(root, UUID.randomUUID(), set("목록")).andExpect(status().isCreated());

        list(root, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.devCount").value(100))
                .andExpect(jsonPath("$.testCount").value(300))
                .andExpect(jsonPath("$.items.length()").value(400))
                .andExpect(jsonPath("$.items[0].purpose").value("dev"))
                .andExpect(jsonPath("$.items[0].question").value("질문 0 목록"))
                .andExpect(jsonPath("$.items[0].expectedAnswer").value("답 0"))
                .andExpect(jsonPath("$.items[0].requiredFacts[0]").value("사실 0"))
                .andExpect(jsonPath("$.items[0].optionalFacts.length()").value(0))
                .andExpect(jsonPath("$.items[0].evidence_spans[0].doc_id").value("4101"))
                .andExpect(jsonPath("$.items[0].evidence_spans[0].end_char").value(155))
                .andExpect(jsonPath("$.items[0].updatedAt").value(org.hamcrest.Matchers.endsWith("+09:00")))
                .andExpect(jsonPath("$.items[399].question").value("질문 399 목록"));
    }

    @Test
    @DisplayName("API-052 용도로 좁히면 그 용도 문항만 주고 수는 전체 용도별로 준다. 필수 사실이 없으면 null")
    void listByPurpose() throws Exception {
        upload(root, UUID.randomUUID(), set("좁히기")).andExpect(status().isCreated());
        jdbc.update("update golden_questions set required_facts = null where question = '질문 0 좁히기'");

        list(root, "dev")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.devCount").value(100))
                .andExpect(jsonPath("$.testCount").value(300))
                .andExpect(jsonPath("$.items.length()").value(100))
                .andExpect(jsonPath("$.items[*].purpose").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.is("dev"))))
                .andExpect(jsonPath("$.items[0].requiredFacts").value(org.hamcrest.Matchers.nullValue()));
        list(root, "test").andExpect(jsonPath("$.items.length()").value(300));
    }

    @Test
    @DisplayName("API-052 로그인 안 하면 401, 슈퍼어드민이 아니면 403, 용도가 틀리면 422")
    void listGuards() throws Exception {
        list(null, null).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        list(login(email, "test"), null).andExpect(status().isForbidden());

        list(root, "prod").andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("purpose"));
    }
}
