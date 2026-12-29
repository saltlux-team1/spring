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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;

@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class GoldenQuestionEditIntegrationTest {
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

    /** API-052 로 읽은 index 번째 문항 (0~99 개발용, 100~399 시험용) */
    private JsonNode item(int index) throws Exception {
        return json.readTree(mvc.perform(get(URL).cookie(root)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("items").get(index);
    }

    /** 읽은 문항을 그대로 저장하는 본문 */
    private ObjectNode bodyOf(JsonNode item) {
        ObjectNode body = json.createObjectNode();
        for (String field : List.of("question", "expectedAnswer", "requiredFacts", "optionalFacts", "evidence_spans")) {
            body.set(field, item.get(field));
        }
        body.set("baseUpdatedAt", item.get("updatedAt"));
        return body;
    }

    private ResultActions edit(Cookie session, String id, Object body) throws Exception {
        var req = put(URL + "/" + id).contentType("application/json").content(json.writeValueAsString(body));
        if (session != null) req.cookie(session);
        return mvc.perform(req);
    }

    private static String id(JsonNode item) {
        return item.get("id").asString();
    }

    @Test
    @DisplayName("질문·기대 답·사실·정답 구간을 함께 고치고, 용도는 보내도 바꾸지 않는다")
    void editAll() throws Exception {
        JsonNode before = item(0);
        ObjectNode body = bodyOf(before);
        body.put("purpose", "test");
        body.put("question", " 월말 정산 마감일은? ");
        body.put("expectedAnswer", "매월 마지막 영업일 오후 6시");
        body.putArray("requiredFacts").add("매월 마지막 영업일").add("오후 6시");
        body.putArray("optionalFacts").add("영업일 기준");
        ObjectNode span = body.putArray("evidence_spans").addObject();
        span.put("doc_id", "4200");
        span.put("start_char", 0);
        span.put("end_char", 7);

        String response = edit(root, id(before), body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.goldenQuestion.id").value(id(before)))
                .andExpect(jsonPath("$.goldenQuestion.purpose").value("dev"))
                .andExpect(jsonPath("$.goldenQuestion.question").value("월말 정산 마감일은?"))
                .andExpect(jsonPath("$.goldenQuestion.requiredFacts.length()").value(2))
                .andExpect(jsonPath("$.goldenQuestion.optionalFacts[0]").value("영업일 기준"))
                .andExpect(jsonPath("$.goldenQuestion.evidence_spans[0].doc_id").value("4200"))
                .andExpect(jsonPath("$.goldenQuestion.updatedAt").value(org.hamcrest.Matchers.endsWith("+09:00")))
                .andReturn().getResponse().getContentAsString();

        // 응답이 실제로 저장된 값과 같다
        assertThat(item(0)).isEqualTo(json.readTree(response).get("goldenQuestion"));
    }

    @Test
    @DisplayName("사실만 고쳐도 updatedAt 이 바뀌고, 응답의 updatedAt 으로 이어서 고칠 수 있다. 시간대 표기는 달라도 된다")
    void editFactsOnly() throws Exception {
        JsonNode before = item(0);
        ObjectNode body = bodyOf(before);
        body.putArray("requiredFacts").add("새 사실");
        String utc = OffsetDateTime.parse(before.get("updatedAt").asString())
                .withOffsetSameInstant(ZoneOffset.UTC).toString();
        body.put("baseUpdatedAt", utc);

        JsonNode saved = json.readTree(edit(root, id(before), body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("goldenQuestion");

        assertThat(OffsetDateTime.parse(saved.get("updatedAt").asString()))
                .isAfter(OffsetDateTime.parse(before.get("updatedAt").asString()));
        edit(root, id(before), bodyOf(saved)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("읽은 뒤 먼저 저장된 문항이면 409 STALE_VERSION, 먼저 저장한 내용을 지킨다")
    void stale() throws Exception {
        JsonNode before = item(0);
        ObjectNode first = bodyOf(before);
        first.put("expectedAnswer", "먼저");
        ObjectNode late = bodyOf(before);
        late.put("expectedAnswer", "나중");

        edit(root, id(before), first).andExpect(status().isOk());
        edit(root, id(before), late)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("STALE_VERSION"))
                .andExpect(jsonPath("$.message").value("다른 창이나 기기에서 먼저 저장했어요. 최신 내용을 확인해 주세요."));

        assertThat(item(0).get("expectedAnswer").asString()).isEqualTo("먼저");
    }

    @Test
    @DisplayName("같은 용도나 다른 용도에 같은 질문이 있으면 409 DUPLICATE_QUESTION")
    void duplicate() throws Exception {
        JsonNode dev = item(0);
        for (int other : new int[] {1, 399}) {
            ObjectNode body = bodyOf(dev);
            body.put("question", " 질문 " + other + " ");
            edit(root, id(dev), body)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.businessCode").value("DUPLICATE_QUESTION"));
        }
        assertThat(item(0)).isEqualTo(dev);
    }

    @Test
    @DisplayName("두 슈퍼어드민이 서로 다른 문항을 동시에 같은 질문으로 고치면 하나만 저장한다")
    void concurrentDuplicate() throws Exception {
        String email = "root" + UUID.randomUUID() + "@example.org";
        Member second = accounts.create(email, null, "test");
        second.grant("super_admin");
        members.save(second);
        List<Cookie> sessions = List.of(root, login(email, "test"));
        List<JsonNode> items = List.of(item(0), item(399));

        CountDownLatch go = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Cookie session = sessions.get(i);
                JsonNode target = items.get(i);
                ObjectNode body = bodyOf(target);
                body.put("question", "동시에 고친 질문");
                calls.add(pool.submit(() -> {
                    go.await();
                    return edit(session, id(target), body).andReturn().getResponse().getStatus();
                }));
            }
            go.countDown();
            for (var call : calls) statuses.add(call.get(30, TimeUnit.SECONDS));
        }

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
    }

    @Test
    @DisplayName("이미 시작한 평가는 시작 때 복사한 질문·사실·정답 구간을 그대로 쓴다")
    void startedRunKeepsCopy() throws Exception {
        mvc.perform(post("/api/v1/admin/eval-runs").cookie(root).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content("{\"purpose\":\"dev\",\"searchMode\":\"graph\"}"))
                .andExpect(status().isAccepted());
        JsonNode before = item(0);
        String copy = "select row(question, expected_answer, required_facts, optional_facts, evidence_spans)::text "
                + "from eval_results where golden_question_id = ?";
        String fixed = jdbc.queryForObject(copy, String.class, Long.valueOf(id(before)));

        ObjectNode body = bodyOf(before);
        body.put("question", "바뀐 질문");
        body.put("expectedAnswer", "바뀐 답");
        body.putArray("requiredFacts").add("바뀐 사실");
        body.putArray("evidence_spans");
        edit(root, id(before), body).andExpect(status().isOk());

        assertThat(jdbc.queryForObject(copy, String.class, Long.valueOf(id(before)))).isEqualTo(fixed);
    }

    @Test
    @DisplayName("로그인 안 하면 401, 슈퍼어드민이 아니면 403, 문항이 없거나 ID 형식이 틀리면 404, 본문이 틀리면 422")
    void guards() throws Exception {
        JsonNode item = item(0);
        ObjectNode body = bodyOf(item);
        edit(null, id(item), body).andExpect(status().isUnauthorized());

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accounts.create(email, companies.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        members.save(admin);
        edit(login(email, "test"), id(item), body).andExpect(status().isForbidden());

        for (String id : List.of("9999999999", "abc", "0", "01")) {
            edit(root, id, body).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        }

        body.remove("evidence_spans");
        edit(root, id(item), body).andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("evidence_spans"))
                .andExpect(jsonPath("$.errors[0].reason").value("required"));
        mvc.perform(put(URL + "/" + id(item)).cookie(root).contentType("application/json").content("{"))
                .andExpect(status().is(422));
        assertThat(item(0)).isEqualTo(item);
    }
}
