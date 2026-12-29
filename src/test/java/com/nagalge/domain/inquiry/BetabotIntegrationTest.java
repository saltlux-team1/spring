package com.nagalge.domain.inquiry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.evidence.dto.EvidenceDto.*;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Citation;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Item;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService.ApprovedCandidate;
import com.nagalge.domain.knowledge.service.GraphApprovalService;
import com.nagalge.global.security.RunScope;
import com.nagalge.global.security.RunScopes;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** API-044 베타봇 대화 보기, API-045 베타봇에 묻기. AI 서버는 약속한 응답만 돌려주는 가짜 HTTP 서버를 쓴다 */
@SpringBootTest(properties = {"nagalge.internal.backend-service-token=test-backend", "nagalge.ai.timeout=1s"})
@AutoConfigureMockMvc
class BetabotIntegrationTest {
    private static final HttpServer AI = start();
    private static final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private static final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
    private static volatile int aiStatus;
    private static volatile String aiBody;
    private static volatile Runnable beforeReply;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired RunScopes runScopes;
    @Autowired GraphApprovalService graph;
    @MockitoSpyBean ApprovedEvidenceService approved;

    private long company, handover, chunk1, chunk2, otherChunk;
    private Member supervisor, successor;
    private Cookie cookie;

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task);
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/internal/v1/beta-answers", exchange -> {
                requests.add(new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes()));
                Map<String, String> sent = new HashMap<>();
                for (String name : List.of("Authorization", "X-Run-Scope", "X-Trace-Id"))
                    sent.put(name, exchange.getRequestHeaders().getFirst(name));
                headers.add(sent);
                beforeReply.run();
                byte[] body = aiBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(aiStatus, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void aiServer(DynamicPropertyRegistry registry) {
        registry.add("nagalge.ai.base-url", () -> "http://127.0.0.1:" + AI.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        AI.stop(0);
    }

    @BeforeEach
    void setup() throws Exception {
        requests.clear();
        headers.clear();
        beforeReply = () -> {};

        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        supervisor = member(saved);
        jdbc.update("update members set is_supervisor = true where id = ?", id(supervisor));
        successor = member(saved);
        cookie = login(successor);

        handover = handover();
        long material = material(handover);
        chunk1 = chunk(handover, material, 1);
        chunk2 = chunk(handover, material, 2);
        long other = handover();
        otherChunk = chunk(other, material(other), 1);

        doReturn(Map.of(chunkRef(chunk1), allowedChunk(chunk1, "1행"),
                chunkRef(chunk2), allowedChunk(chunk2, "2행")))
                .when(approved).find(eq(company), eq(handover), anyLong());
        reply("answered", "1,200원이에요.", List.of(chunk1), List.of());
    }

    @Test
    @DisplayName("201: 답과 근거를 저장하고 돌려준다")
    void askSavesAndReturnsAnswer() throws Exception {
        reply("answered", "1,200원이에요.", List.of(chunk1, chunk1),
                List.of(Map.of("value", "1,100원", "evidence", refs(List.of(chunk2)))));
        ask(cookie, handover, UUID.randomUUID(), "단가가 얼마예요?")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.id").isString())
                .andExpect(jsonPath("$.message.question").value("단가가 얼마예요?"))
                .andExpect(jsonPath("$.message.result").value("answered"))
                .andExpect(jsonPath("$.message.answer").value("1,200원이에요."))
                .andExpect(jsonPath("$.message.evidences.length()").value(1))
                .andExpect(jsonPath("$.message.evidences[0].no").value(1))
                .andExpect(jsonPath("$.message.evidences[0].kind").value("chunk"))
                .andExpect(jsonPath("$.message.evidences[0].label").value("단가표.xlsx > 1행"))
                .andExpect(jsonPath("$.message.conflicts[0].value").value("1,100원"))
                .andExpect(jsonPath("$.message.conflicts[0].evidences[0].no").value(2))
                .andExpect(jsonPath("$.message.askedAt").value(org.hamcrest.Matchers.endsWith("+09:00")))
                .andExpect(jsonPath("$.message.inquiryId").value(org.hamcrest.Matchers.nullValue()));

        JsonNode sent = requests.getFirst();
        assertEquals(String.valueOf(company), sent.at("/scope/companyId").asString());
        assertEquals(String.valueOf(handover), sent.at("/scope/handoverId").asString());
        assertEquals(0, sent.at("/history").size());
        assertEquals("Bearer test-backend", headers.getFirst().get("Authorization"));
        RunScope scope = runScopes.verify(headers.getFirst().get("X-Run-Scope"));
        assertTrue(scope.allows(RunScope.FIND_APPROVED_EVIDENCE, String.valueOf(company), String.valueOf(handover),
                "run-beta-" + handover + "-" + headers.getFirst().get("X-Trace-Id")));
        assertEquals(1, count("handover_documents where handover_id = " + handover + " and id = " + scope.documentId()));
        assertEquals(32, headers.getFirst().get("X-Trace-Id").length());

        assertEquals(1, count("betabot_evidences where chunk_id = " + chunk1));
        assertEquals(1, count("ai_calls where message_id is not null and cost_usd = 0.006"));
        assertEquals(1, count("ai_tool_calls where call_index = 0 and arguments ->> 'limit' = '20'"));
        assertEquals(1, count("betabot_messages where response_ms >= 0 and document_id is not null"));
    }

    @Test
    @DisplayName("201: 같은 질문을 다시 보내면 저장한 답을 준다. 409: 같은 ID로 다른 질문")
    void askAgainReturnsSavedAnswer() throws Exception {
        UUID key = UUID.randomUUID();
        String first = ask(cookie, handover, key, "단가?").andReturn().getResponse().getContentAsString();
        String second = ask(cookie, handover, key, "단가?").andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertEquals(json.readTree(first), json.readTree(second));
        assertEquals(1, requests.size());
        ask(cookie, handover, key, "다른 질문").andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    @DisplayName("앞에서 답한 질문만 최근 6개까지 오래된 순으로 AI 서버에 보낸다")
    void askSendsRecentHistory() throws Exception {
        for (int i = 1; i <= 7; i++) ask(cookie, handover, UUID.randomUUID(), "질문" + i).andExpect(status().isCreated());
        reply("unknown", null, List.of(), List.of());
        ask(cookie, handover, UUID.randomUUID(), "모르는 질문").andExpect(status().isCreated());
        requests.clear();
        ask(cookie, handover, UUID.randomUUID(), "그거 언제 바뀌었어?");
        JsonNode history = requests.getFirst().at("/history");
        assertEquals(6, history.size());
        assertEquals("질문2", history.at("/0/question").asString());
        assertEquals("1,200원이에요.", history.at("/0/answer").asString());
        assertEquals("질문7", history.at("/5/question").asString());
    }

    @Test
    @DisplayName("201: 모름과 업무 밖은 답과 근거 없이 준다")
    void askReturnsNoAnswerWhenUnknown() throws Exception {
        for (String verdict : List.of("unknown", "out_of_scope")) {
            reply(verdict, null, List.of(), List.of());
            ask(cookie, handover, UUID.randomUUID(), "질문").andExpect(status().isCreated())
                    .andExpect(jsonPath("$.message.result").value(verdict))
                    .andExpect(jsonPath("$.message.answer").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.message.evidences.length()").value(0));
        }
        // 답했지만 이 건의 근거가 하나도 없으면 모름으로 바꾼다
        reply("answered", "지어낸 답", List.of(otherChunk), List.of());
        ask(cookie, handover, UUID.randomUUID(), "질문").andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.result").value("unknown"))
                .andExpect(jsonPath("$.message.answer").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("401·403·404·409: 공개된 건의 후임자만 물을 수 있다")
    void askRequiresSuccessor() throws Exception {
        expect(ask(null, handover, UUID.randomUUID(), "질문"), 401, "UNAUTHENTICATED");
        expect(ask(login(supervisor), handover, UUID.randomUUID(), "질문"), 403, "FORBIDDEN");
        Member stranger = member(companies.save(new Member.Company("다른 회사")));
        expect(ask(login(stranger), handover, UUID.randomUUID(), "질문"), 404, "NOT_FOUND");
        expect(ask(cookie, 999_999_999L, UUID.randomUUID(), "질문"), 404, "NOT_FOUND");
        expect(ask(cookie, handover(false), UUID.randomUUID(), "질문"), 409, "NOT_PUBLISHED");
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", handover);
        expect(ask(cookie, handover, UUID.randomUUID(), "질문"), 404, "NOT_FOUND");
        assertEquals(0, requests.size());
    }

    @Test
    @DisplayName("422: 빈 질문, 질문 ID 없음, 1000자 넘는 질문")
    void askValidatesQuestion() throws Exception {
        expect(ask(cookie, handover, UUID.randomUUID(), " "), 422, "VALIDATION_FAILED");
        expect(ask(cookie, handover, null, "질문"), 422, "VALIDATION_FAILED");
        expect(ask(cookie, handover, UUID.randomUUID(), "가".repeat(1001)), 422, "QUESTION_TOO_LONG");
        assertEquals(0, requests.size());
        ask(cookie, handover, UUID.randomUUID(), "가".repeat(1000)).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("AI 서버 오류를 화면 오류로 바꾼다")
    void askConvertsAiErrors() throws Exception {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("AI_UNAVAILABLE", "AI_UNAVAILABLE 503");
        cases.put("EVIDENCE_STORE_UNAVAILABLE", "AI_UNAVAILABLE 503");
        cases.put("AI_PROVIDER_LIMIT", "AI_PROVIDER_LIMIT 503");
        cases.put("AI_PROVIDER_UNCONFIGURED", "AI_PROVIDER_UNCONFIGURED 503");
        cases.put("AI_TIMEOUT", "AI_TIMEOUT 504");
        cases.put("AI_ANSWER_INCOMPLETE", "AI_ANSWER_INCOMPLETE 502");
        cases.put("AI_OUTPUT_INVALID", "AI_ANSWER_INCOMPLETE 502");
        cases.put("HANDOVER_UNAVAILABLE", "NOT_FOUND 404");
        cases.put("SERVICE_UNAUTHORIZED", "INTERNAL 500");
        aiStatus = 503;
        for (Map.Entry<String, String> entry : cases.entrySet()) {
            aiBody = json.writeValueAsString(Map.of("businessCode", entry.getKey()));
            String[] expected = entry.getValue().split(" ");
            expect(ask(cookie, handover, UUID.randomUUID(), "질문"), Integer.parseInt(expected[1]), expected[0]);
        }
        // 장애 5건만 오류로 남고, 끊긴 답 등은 남지 않는다
        assertEquals(5, count("betabot_messages where result = 'error'"));
        assertEquals(5, count("betabot_messages"));

        aiStatus = 200;
        for (String broken : List.of("{\"verdict\":\"answered\",\"answer\":\" \"}", "{\"verdict\":\"answ")) {
            aiBody = broken;
            expect(ask(cookie, handover, UUID.randomUUID(), "질문"), 502, "AI_ANSWER_INCOMPLETE");
        }
    }

    @Test
    @DisplayName("504: AI 시간 초과. 다시 보내면 답으로 바뀐다")
    void askTimeoutCanBeRetried() throws Exception {
        UUID key = UUID.randomUUID();
        beforeReply = () -> sleep(1500);
        expect(ask(cookie, handover, key, "질문"), 504, "AI_TIMEOUT");
        assertEquals(1, count("betabot_messages where result = 'error'"));
        beforeReply = () -> {};
        ask(cookie, handover, key, "질문").andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.result").value("answered"));
        assertEquals(1, count("betabot_messages"));
    }

    @Test
    @DisplayName("409: 앞 질문에 답하는 중. 다른 요청은 막지 않는다")
    void askRejectsWhileAnswering() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        beforeReply = () -> {
            arrived.countDown();
            await(release);
        };
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<ResultActions> first = executor.submit(() -> ask(cookie, handover, UUID.randomUUID(), "질문1"));
            assertTrue(arrived.await(5, TimeUnit.SECONDS));
            expect(ask(cookie, handover, UUID.randomUUID(), "질문2"), 409, "ANSWER_IN_PROGRESS");
            // AI 를 기다리는 동안 회원 행을 잠그고 있지 않다
            assertEquals(1, jdbc.queryForList("select id from members where id = ? for update nowait", id(successor)).size());
            release.countDown();
            first.get(5, TimeUnit.SECONDS).andExpect(status().isCreated());
        }
        beforeReply = () -> {};
        ask(cookie, handover, UUID.randomUUID(), "질문3").andExpect(status().isCreated());
    }

    @Test
    @DisplayName("404: 답하는 사이 권한이 끝나면 저장하지 않는다")
    void askDoesNotSaveWhenAccessEnded() throws Exception {
        beforeReply = () -> jdbc.update(
                "update handover_access set ended_at = now(), end_reason = 'test' where handover_id = ? and role = 'successor'", handover);
        expect(ask(cookie, handover, UUID.randomUUID(), "질문"), 404, "NOT_FOUND");
        assertEquals(0, count("betabot_messages"));
    }

    @Test
    @DisplayName("200: 본인의 대화를 오래된 순으로 본다")
    void listReturnsOwnConversation() throws Exception {
        list(cookie, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        reply("answered", "1,200원이에요.", List.of(chunk2, chunk1), List.of());
        ask(cookie, handover, UUID.randomUUID(), "질문1").andExpect(status().isCreated());

        aiStatus = 503;
        aiBody = json.writeValueAsString(Map.of("businessCode", "AI_UNAVAILABLE"));
        expect(ask(cookie, handover, UUID.randomUUID(), "장애"), 503, "AI_UNAVAILABLE");

        reply("unknown", null, List.of(), List.of());
        ask(cookie, handover, UUID.randomUUID(), "질문2").andExpect(status().isCreated());

        // 다른 회원의 대화와 문의
        long first = jdbc.queryForObject(
                "select id from betabot_messages where handover_id = ? and question = '질문1'", Long.class, handover);
        jdbc.update("""
                insert into betabot_messages
                    (company_id, handover_id, member_id, document_id, client_question_id, question, result)
                select company_id, handover_id, ?, document_id, gen_random_uuid(), '남의 질문', 'unknown'
                  from betabot_messages where id = ?
                """, id(supervisor), first);
        long inquiry = jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status)
                values (?, ?, ?, ?, '문의', 'sent') returning id
                """, Long.class, company, handover, first, id(successor));

        list(cookie, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(String.valueOf(first)))
                .andExpect(jsonPath("$.items[0].question").value("질문1"))
                .andExpect(jsonPath("$.items[0].answer").value("1,200원이에요."))
                .andExpect(jsonPath("$.items[0].evidences.length()").value(2))
                .andExpect(jsonPath("$.items[0].evidences[0].no").value(1))
                .andExpect(jsonPath("$.items[0].evidences[0].label").value("단가표.xlsx > 2행"))
                .andExpect(jsonPath("$.items[0].evidences[1].label").value("단가표.xlsx > 1행"))
                .andExpect(jsonPath("$.items[0].conflicts.length()").value(0))
                .andExpect(jsonPath("$.items[0].askedAt").value(org.hamcrest.Matchers.endsWith("+09:00")))
                .andExpect(jsonPath("$.items[0].inquiryId").value(String.valueOf(inquiry)))
                .andExpect(jsonPath("$.items[1].question").value("질문2"))
                .andExpect(jsonPath("$.items[1].result").value("unknown"))
                .andExpect(jsonPath("$.items[1].inquiryId").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("401·403·404·409: 공개된 건의 후임자만 대화를 볼 수 있다")
    void listRequiresSuccessor() throws Exception {
        expect(list(null, handover), 401, "UNAUTHENTICATED");
        expect(list(login(supervisor), handover), 403, "FORBIDDEN");

        Member stranger = member(companies.save(new Member.Company("다른 회사")));
        expect(list(login(stranger), handover), 404, "NOT_FOUND");
        expect(list(cookie, "abc"), 404, "NOT_FOUND");
        expect(list(cookie, handover(false)), 409, "NOT_PUBLISHED");

        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", handover);
        expect(list(cookie, handover), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("200: 답마다 그때의 승인본으로 근거를 보여준다")
    void listUsesDocumentOfEachAnswer() throws Exception {
        long question = jdbc.queryForObject("""
                insert into handover_questions (company_id, handover_id, section_order, section_name, question_order,
                    question_text, is_required) values (?, ?, 1, '정산', 1, '한빛상사 단가', true) returning id
                """, Long.class, company, handover);
        long v1 = jdbc.queryForObject(
                "select id from handover_documents where handover_id = ?", Long.class, handover);
        EvidenceRef item = new EvidenceRef(EvidenceKind.approved_item, Long.toString(question));
        doReturn(Map.of(item, new ApprovedCandidate(new Candidate(item, "한빛상사 단가: 1,200원",
                new Source(SourceKind.approved, null, null, null), 0, null, null, null), "승인본 > 한빛상사 단가")))
                .when(approved).find(company, handover, v1);

        replyWithRefs("answered", "1,200원", List.of(
                Map.of("kind", "approved_item", "id", Long.toString(question))), List.of());
        ask(cookie, handover, UUID.randomUUID(), "질문1").andExpect(status().isCreated());
        ask(cookie, handover, UUID.randomUUID(), "질문2").andExpect(status().isCreated());

        // 문의 답변으로 새 승인본이 생긴 뒤의 답
        long v2 = newVersion();
        doReturn(Map.of(chunkRef(chunk1), allowedChunk(chunk1, "1행"))).when(approved).find(company, handover, v2);
        reply("answered", "새 답", List.of(chunk1), List.of());
        ask(cookie, handover, UUID.randomUUID(), "질문3").andExpect(status().isCreated());

        clearInvocations(approved);
        list(cookie, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].answer").value("1,200원"))
                .andExpect(jsonPath("$.items[0].evidences[0].kind").value("approved_item"))
                .andExpect(jsonPath("$.items[0].evidences[0].label").value("승인본 > 한빛상사 단가"))
                .andExpect(jsonPath("$.items[1].evidences[0].kind").value("approved_item"))
                .andExpect(jsonPath("$.items[2].answer").value("새 답"))
                .andExpect(jsonPath("$.items[2].evidences[0].label").value("단가표.xlsx > 1행"));
        verify(approved, times(1)).find(company, handover, v1);
        verify(approved, times(1)).find(company, handover, v2);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
    void 공개된_승인본_답변과_출처만_검색하고_저장한다() throws Exception {
        long question = linkApproval(true);
        UUID key = UUID.randomUUID();
        replyWithRefs("answered", "1,200원", List.of(
                Map.of("kind", "approved_item", "id", Long.toString(question)),
                Map.of("kind", "chunk", "id", Long.toString(chunk1))), List.of());
        var search = new CompletableFuture<JsonNode>();
        beforeReply = () -> search.complete(findEvidence("단가"));

        var first = ask(cookie, handover, key, "단가")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.answer").value("1,200원"))
                .andExpect(jsonPath("$.message.evidences[0].kind").value("approved_item"))
                .andExpect(jsonPath("$.message.evidences[0].label").value("승인본 > 한빛상사 단가"))
                .andExpect(jsonPath("$.message.evidences[1].label").value("단가표.xlsx > 1행"))
                .andReturn().getResponse().getContentAsString();
        var hits = new HashMap<String, JsonNode>();
        search.get(2, TimeUnit.SECONDS).path("candidates").forEach(hit ->
                hits.put(hit.at("/evidence/kind").asString() + ":" + hit.at("/evidence/id").asString(), hit));
        assertEquals(Set.of("approved_item:" + question, "chunk:" + chunk1), hits.keySet());
        assertTrue(hits.get("approved_item:" + question).path("text").asString().contains("1,200원"));
        assertEquals("1행", hits.get("chunk:" + chunk1).at("/source/location").asString());
        assertEquals(1, count("betabot_evidences where question_id = " + question));
        assertEquals(1, count("betabot_evidences where chunk_id = " + chunk1));

        var replay = ask(cookie, handover, key, "단가").andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertEquals(json.readTree(first), json.readTree(replay));
        assertEquals(1, requests.size());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
    void 비교용_출처를_섞은_AI_응답은_모름으로_저장한다() throws Exception {
        linkApproval(true);
        reply("answered", "비교용 자료값", List.of(chunk1, chunk2), List.of());
        ask(cookie, handover, UUID.randomUUID(), "단가")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.result").value("unknown"))
                .andExpect(jsonPath("$.message.evidences.length()").value(0));
        assertEquals(0, count("betabot_evidences"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
    void 미공개_리비전에서는_다른_승인_리비전이나_자료로_대체하지_않는다() throws Exception {
        linkApproval(false);
        var search = new CompletableFuture<JsonNode>();
        beforeReply = () -> search.complete(findEvidence("단가"));
        ask(cookie, handover, UUID.randomUUID(), "단가")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message.result").value("unknown"))
                .andExpect(jsonPath("$.message.evidences.length()").value(0));
        assertEquals(0, search.get(2, TimeUnit.SECONDS).path("candidates").size());
    }

    /* 문의 답변으로 생긴 두 번째 승인본 */
    private long newVersion() {
        long inquiry = jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status)
                select company_id, handover_id, id, member_id, '문의', 'sent' from betabot_messages
                 where handover_id = ? order by id limit 1 returning id
                """, Long.class, handover);

        return jdbc.queryForObject("""
                insert into handover_documents (company_id, handover_id, version_no, inquiry_id, content)
                values (?, ?, 2, ?, '{}') returning id
                """, Long.class, company, handover, inquiry);
    }

    private long linkApproval(boolean publish) {
        UUID revision = UUID.randomUUID();
        handover = handover(true, revision);
        long material = material(handover);
        chunk1 = chunk(handover, material, 1);
        chunk2 = chunk(handover, material, 2);
        reply("answered", "1,200원이에요.", List.of(chunk1), List.of());
        doCallRealMethod().when(approved).find(eq(company), eq(handover), anyLong());
        long question = jdbc.queryForObject("""
                insert into handover_questions (company_id, handover_id, section_order, section_name, question_order,
                    question_text, is_required) values (?, ?, 1, '정산', 1, '한빛상사 단가', true) returning id
                """, Long.class, company, handover);
        var scope = new GraphExtractionRequest.Scope(Long.toString(company), Long.toString(handover));
        var snapshot = new GraphApprovalSnapshot(List.of(new Item(Long.toString(question),
                "한빛상사 단가", "1,200원", "1,100원", List.of(
                new Citation(Target.CONTENT, Kind.MATERIAL, Long.toString(chunk1), "단가표.xlsx", "1행", null),
                new Citation(Target.MATERIAL_VALUE, Kind.MATERIAL, Long.toString(chunk2), "단가표.xlsx", "2행", null)))));
        graph.prepare(scope, revision, snapshot);
        UUID publishedRevision = publish ? revision : UUID.randomUUID();
        if (!publish) graph.prepare(scope, publishedRevision, snapshot);
        graph.publish(scope, publishedRevision);
        return question;
    }

    private JsonNode findEvidence(String query) {
        try {
            String token = headers.getLast().get("X-Run-Scope");
            var scope = runScopes.verify(token);
            var body = Map.of("scope", Map.of("companyId", scope.companyId(), "handoverId", scope.handoverId()),
                    "conversationId", scope.runId(), "queryText", query,
                    "queryVector", Collections.nCopies(3072, 0), "limit", 20);
            return json.readTree(mvc.perform(post("/internal/v1/evidence-searches")
                            .header("Authorization", "Bearer test-token").header("X-Run-Scope", token)
                            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static EvidenceRef chunkRef(long id) {
        return new EvidenceRef(EvidenceKind.chunk, Long.toString(id));
    }

    private static ApprovedCandidate allowedChunk(long id, String location) {
        return new ApprovedCandidate(new Candidate(chunkRef(id), "한빛상사 단가",
                new Source(SourceKind.material, "단가표.xlsx", location, null), 0, null, null, null),
                "단가표.xlsx > " + location);
    }

    // ---- 요청과 가짜 응답 ----

    private ResultActions list(Cookie session, Object handoverId) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/v1/handovers/" + handoverId + "/betabot/messages");
        if (session != null) request.cookie(session);

        return mvc.perform(request);
    }

    private ResultActions ask(Cookie session, long handoverId, UUID key, String question) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("question", question));
        if (key != null) body.put("clientQuestionId", key);
        MockHttpServletRequestBuilder request = post("/api/v1/handovers/" + handoverId + "/betabot/messages")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        if (session != null) request.cookie(session);
        return mvc.perform(request);
    }

    private static void expect(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private void reply(String verdict, String answer, List<Long> evidence, List<Object> conflicts) {
        replyWithRefs(verdict, answer, refs(evidence), conflicts);
    }

    private void replyWithRefs(String verdict, String answer, List<Map<String, String>> evidence,
                               List<Object> conflicts) {
        Map<String, Object> body = new HashMap<>();
        body.put("conversationId", "run-1");
        body.put("verdict", verdict);
        body.put("answer", answer);
        body.put("evidence", evidence);
        body.put("conflicts", conflicts);
        Map<String, Object> call = new HashMap<>(Map.of(
                "callRef", "c1", "purpose", "beta_answer", "model", "m", "promptVersion", "beta-1",
                "reasoningSetting", "none", "sentAt", "2026-12-14T13:00:01+09:00", "inputTokens", 1300,
                "outputTokens", 90, "costUsd", 0.006, "totalMs", 3200));
        call.putAll(Map.of("cacheReadTokens", 0, "cacheWriteTokens", 0, "result", "success", "traceId", "t"));
        call.put("firstTokenMs", null);
        call.put("stopReason", null);
        body.put("aiCalls", List.of(call));
        Map<String, Object> tool = new HashMap<>(Map.of(
                "callRef", "c1", "conversationId", "run-1", "toolName", "find_evidence",
                "arguments", Map.of("limit", 20), "result", "success", "calledAt", "2026-12-14T13:00:00+09:00"));
        tool.put("targetId", null);
        body.put("toolCalls", List.of(tool));
        aiStatus = 200;
        aiBody = json.writeValueAsString(body);
    }

    private static List<Map<String, String>> refs(List<Long> ids) {
        return ids.stream().map(id -> Map.of("kind", "chunk", "id", id.toString())).toList();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(900, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- 테스트 데이터 ----

    /* 이번 테스트의 회사에 있는 행만 센다 */
    private int count(String tableAndCondition) {
        String sql = "select count(*) from " + tableAndCondition
                + (tableAndCondition.contains(" where ") ? " and" : " where") + " company_id = " + company;
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static long id(Member member) {
        return Long.parseLong(member.id());
    }

    private Member member(Member.Company of) {
        return accounts.create("beta-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long handover() {
        return handover(true);
    }

    /* 상급자와 후임자가 있는 건. published 면 승인되어 공개된 상태 */
    private long handover(boolean published) {
        return handover(published, null);
    }

    private long handover(boolean published, UUID graphRevision) {
        long id = jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, first_approved_at, close_due_at)
                values (?, gen_random_uuid(), ?, 'ready', case when ? then now() end,
                    case when ? then now() + interval '1 month' end) returning id
                """, Long.class, company, published ? "approved" : "drafting", published, published);
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role) values (?, ?, ?, 'supervisor')",
                company, id, id(supervisor));
        long invitation = jdbc.queryForObject("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, 'successor', ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?) returning id
                """, Long.class, company, id, successor.email, UUID.randomUUID().toString(), id(supervisor), id(successor));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, 'successor', ?)
                """, company, id, id(successor), invitation);
        long approval = jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                values (?, ?, 1, '{}', 'approved', ?) returning id
                """, Long.class, company, id, id(supervisor));
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content,
                    graph_revision) values (?, ?, 1, ?, '{}', ?)
                """, company, id, approval, graphRevision);
        return id;
    }

    private long material(long handoverId) {
        return jdbc.queryForObject("""
                insert into handover_materials
                    (company_id, handover_id, origin, file_name, file_format, size_bytes, content_hash, status, added_by)
                values (?, ?, 'upload', '단가표.xlsx', 'xlsx', 1, ?, 'succeeded', ?) returning id
                """, Long.class, company, handoverId, UUID.randomUUID().toString(), id(supervisor));
    }

    private long chunk(long handoverId, long materialId, int no) {
        return jdbc.queryForObject("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, ?, '한빛상사 단가', ?) returning id
                """, Long.class, company, handoverId, materialId, no, no + "행");
    }
}
