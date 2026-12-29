package com.nagalge.domain.latestitem;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.repository.CloseJobRepository;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.latestitem.service.LatestPickScheduler;
import com.nagalge.domain.latestitem.service.LatestPickWorker;
import com.nagalge.domain.material.service.MaterialRoundService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

// JOB-04 최신본 고르기. AI 서버는 같은 모양으로 답하는 가짜를 쓰고 그래프는 값만 돌려준다
@SpringBootTest
class LatestPickIntegrationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final List<JsonNode> SENT = Collections.synchronizedList(new ArrayList<>());
    private static final HttpServer AI = server();
    private static volatile Function<JsonNode, Reply> answer;

    record Reply(int status, Object body) {}

    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired CloseJobRepository closeJobRepository;
    @Autowired MaterialRoundService materialRoundService;
    @Autowired LatestPickWorker latestPickWorker;
    @Autowired LatestPickScheduler latestPickScheduler;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean GraphPersistenceService graphPersistenceService;

    private long company, handover, member, material;
    private int chunkCount;
    private final List<DraftFact> facts = new ArrayList<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("nagalge.ai.base-url", () -> "http://127.0.0.1:" + AI.getAddress().getPort());
        registry.add("nagalge.internal.backend-service-token", () -> "test-token");
        registry.add("nagalge.latest.enabled", () -> "true");
        registry.add("nagalge.latest.poll-interval", () -> "1h"); // 테스트가 직접 한 건씩 돌린다
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/v1/latest-groupings", exchange -> {
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                SENT.add(request);
                boolean hasHeaders = "Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && exchange.getRequestHeaders().getFirst("X-Run-Scope") != null
                        && exchange.getRequestHeaders().getFirst("X-Trace-Id") != null;
                Reply reply = hasHeaders ? answer.apply(request) : new Reply(401, Map.of());
                byte[] bytes = JSON.writeValueAsBytes(reply.body());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        AI.stop(0);
    }

    @BeforeEach
    void setup() {
        // 다른 테스트가 남긴 작업은 가져오지 않는다
        jdbc.update("update jobs set run_at = 'infinity' where kind = 'latest_pick' and finished_at is null");
        SENT.clear();
        answer = LatestPickIntegrationTest::groupByItem;
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        member = Long.parseLong(accounts.create("latest-" + UUID.randomUUID() + "@example.org", saved, "test").id());
        handover = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'processing') returning id
                """, company);
        material = insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format, size_bytes,
                                                content_hash, status, added_by)
                values (?, ?, 'upload', 'a.pdf', 'pdf', 1, ?, 'succeeded', ?) returning id
                """, company, handover, UUID.randomUUID().toString().replace("-", "").repeat(2), member);
        when(graphPersistenceService.findDraft(any())).thenAnswer(call -> List.copyOf(facts));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id = ?", company);
    }

    // ---- 등록 ----

    @Test
    @DisplayName("자료 처리가 완료로 바뀔 때 한 번만 등록한다")
    void enqueuesOncePerCompletion() {
        materialRoundService.settle(company, handover);
        materialRoundService.settle(company, handover);

        assertEquals(List.of("waiting/"), jobs());
    }

    @Test
    @DisplayName("실패한 파일이 남아 있으면 등록하지 않는다")
    void skipsWhenFileFailed() {
        jdbc.update("update handover_materials set status = 'failed', failure_code = 'PARSE_FAILED' where id = ?",
                material);

        materialRoundService.settle(company, handover);

        assertEquals(List.of(), jobs());
    }

    // ---- 고르기 ----

    @Test
    @DisplayName("값이 다른 항목만 목록에 올리고 가장 늦은 값을 추천한다")
    void listsOnlyDifferentValues() {
        addFact("결제일", "매월 10일", "2026-09-10");
        addFact("결제일", "매월 15일", "2026-11-15");
        addFact("담당자", "김 대리", "2026-09-10");
        addFact("담당자", "김 대리", "2026-11-15");
        addFact("단가", "1,100원", null);

        complete();

        assertEquals(List.of("succeeded/"), jobs());
        assertEquals(List.of("결제일/waiting: 매월 10일(2026-09-10), 매월 15일(2026-11-15)*"), items());
        assertEquals(1, count("ai_calls where handover_id = ?", handover));
        JsonNode request = SENT.getFirst();
        assertEquals(Long.toString(company), request.at("/scope/companyId").asString());
        assertEquals(4, request.path("values").size());
        assertEquals("2026-09-10", request.at("/values/0/decidedOn").asString());
        assertTrue(request.at("/values/3/decidedOn").isNull());
    }

    @Test
    @DisplayName("날짜가 없거나 같으면 추천 없이 목록에 올린다")
    void listsWithoutProposal() {
        addFact("결제일", "매월 10일", null);
        addFact("결제일", "매월 15일", null);
        addFact("단가", "1,100원", "2026-09-20");
        addFact("단가", "1,200원", "2026-09-20");

        complete();

        assertEquals(List.of(
                "결제일/waiting: 매월 10일(null), 매월 15일(null)",
                "단가/waiting: 1,100원(2026-09-20), 1,200원(2026-09-20)"), items());
    }

    @Test
    @DisplayName("값이 없으면 AI를 부르지 않고 빈 목록으로 끝낸다")
    void finishesWithoutAiWhenGraphIsEmpty() {
        complete();

        assertEquals(List.of("succeeded/"), jobs());
        assertEquals(List.of(), items());
        assertEquals(0, SENT.size());
    }

    // ---- 다시 고르기 ----

    @Test
    @DisplayName("같은 자료로 다시 돌면 목록이 하나이고 후보 번호도 그대로다")
    void keepsSameListWhenRepeated() {
        addPaymentDay();
        complete();
        List<Long> before = candidateIds();

        completeAgain();

        assertEquals(1, items().size());
        assertEquals(before, candidateIds());
    }

    @Test
    @DisplayName("값이 바뀐 항목만 다시 확정 필요로 바꾸고, 그대로인 확정은 유지한다")
    void reopensOnlyChangedItem() {
        addPaymentDay();
        addFact("단가", "1,100원", "2026-09-10");
        addFact("단가", "1,200원", "2026-11-15");
        complete();
        confirm("결제일", "매월 15일");
        confirm("단가", "1,200원");

        addFact("결제일", "매월 20일", "2026-12-20");
        completeAgain();

        assertEquals(List.of(
                "결제일/reconfirm: 매월 10일(2026-09-10), 매월 15일(2026-11-15), 매월 20일(2026-12-20)*",
                "단가/confirmed: 1,100원(2026-09-10), 1,200원(2026-11-15)*!"), items());
        assertEquals(1, count("latest_items where handover_id = ? and confirmed_at is not null", handover));
    }

    @Test
    @DisplayName("AI가 항목 이름을 다르게 지어도 담긴 값으로 찾아 확정을 유지한다")
    void keepsConfirmationWhenLabelChanges() {
        addPaymentDay();
        complete();
        confirm("결제일", "매월 10일");

        answer = request -> renamed(groupByItem(request), "대금 지급일");
        completeAgain();

        assertEquals(List.of("결제일/confirmed: 매월 10일(2026-09-10)!, 매월 15일(2026-11-15)*"), items());
    }

    @Test
    @DisplayName("확정하지 않은 값이 더 늦은 자료에 다시 나오면 다시 확정하게 한다")
    void reopensWhenRejectedValueBecomesLatest() {
        addPaymentDay();
        complete();
        confirm("결제일", "매월 15일");

        addFact("결제일", "매월 10일", "2026-12-20");
        completeAgain();

        assertEquals(List.of("결제일/reconfirm: 매월 10일(2026-12-20)*, 매월 15일(2026-11-15)"), items());
    }

    @Test
    @DisplayName("고르지 않은 값의 자료만 지우면 확정을 유지하고, 확정한 값의 자료를 지우면 다시 확정하게 한다")
    void followsDeletedMaterials() {
        addPaymentDay();
        addFact("단가", "1,100원", "2026-09-10");
        addFact("단가", "1,200원", "2026-11-15");
        complete();
        confirm("결제일", "매월 15일");
        confirm("단가", "1,200원");

        removeFact("매월 10일");
        removeFact("1,200원");
        completeAgain();

        assertEquals(List.of(
                "결제일/confirmed: 매월 15일(2026-11-15)*!",
                "단가/reconfirm: 1,100원(2026-09-10)*"), items());
    }

    @Test
    @DisplayName("확정 전에 값이 하나만 남으면 목록에서 뺀다")
    void removesItemWhenDifferenceIsGone() {
        addPaymentDay();
        complete();

        removeFact("매월 10일");
        completeAgain();

        assertEquals(List.of(), items());
    }

    // ---- 보완 질문 (JOB-07) ----

    @Test
    @DisplayName("작업본이 있고 다시 확정할 값이 없으면 보완 질문을 등록한다")
    void enqueuesFollowupWhenNothingToReconfirm() {
        addPaymentDay();
        complete();
        confirm("결제일", "매월 15일");
        addWorkItem();

        completeAgain();

        assertEquals(1, count("jobs where handover_id = ? and kind = 'followup' and status = 'waiting'", handover));
    }

    @Test
    @DisplayName("다시 확정할 값이 있으면 보완 질문을 등록하지 않는다")
    void skipsFollowupUntilReconfirmed() {
        addPaymentDay();
        complete();
        confirm("결제일", "매월 15일");
        addWorkItem();

        addFact("결제일", "매월 20일", "2026-12-20");
        completeAgain();

        assertEquals(0, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    @Test
    @DisplayName("작업본이 없으면 보완 질문을 등록하지 않는다")
    void skipsFollowupBeforeFirstDraft() {
        complete();

        assertEquals(0, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    // ---- 실패와 중단 ----

    @Test
    @DisplayName("일시 오류는 총 3회 시도하고, 새로 처리하면 지난 실패를 지운다")
    void retriesThreeTimes() {
        addPaymentDay();
        answer = request -> new Reply(503, Map.of("businessCode", "AI_UNAVAILABLE", "retryable", true));

        complete();
        assertEquals(List.of("waiting/"), jobs());
        assertFalse(latestPickWorker.runNext()); // 30초를 기다린다
        assertEquals(30, delaySeconds(), 5);
        runNow();
        assertEquals(120, delaySeconds(), 5);
        runNow();
        assertEquals(List.of("failed/AI_UNAVAILABLE"), jobs());
        assertEquals(3, SENT.size());

        answer = LatestPickIntegrationTest::groupByItem;
        completeAgain();
        assertEquals(List.of("failed/", "succeeded/"), jobs());
        assertEquals(1, items().size());
    }

    @Test
    @DisplayName("다시 해도 안 되는 오류는 바로 실패로 끝낸다")
    void failsAtOnceWhenNotRetryable() {
        addPaymentDay();
        answer = request -> new Reply(422, Map.of("businessCode", "VALIDATION_FAILED", "retryable", false));

        complete();

        assertEquals(List.of("failed/VALIDATION_FAILED"), jobs());
    }

    @Test
    @DisplayName("값을 빠뜨린 묶음은 저장하지 않고 다시 시도한다. 호출 기록은 남긴다")
    void retriesInvalidGroups() {
        addPaymentDay();
        answer = request -> new Reply(200, Map.of("groups", List.of(), "aiCalls", List.of(aiCall())));

        complete();

        assertEquals(List.of("waiting/"), jobs());
        assertEquals(List.of(), items());
        assertEquals(1, count("ai_calls where handover_id = ?", handover));
    }

    @Test
    @DisplayName("그래프 저장소가 멈췄으면 다시 시도한다")
    void retriesWhenGraphIsDown() {
        when(graphPersistenceService.findDraft(any())).thenThrow(new ServiceUnavailableException("down"));

        complete();
        runNow();
        runNow();

        assertEquals(List.of("failed/GRAPH_STORE_UNAVAILABLE"), jobs());
    }

    @Test
    @DisplayName("고르는 중에 자료를 더 처리하면 결과를 버리고, 처리가 끝난 뒤 다시 고른다")
    void discardsResultWhenNewRoundStarts() {
        addPaymentDay();
        answer = request -> {
            jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
            return groupByItem(request);
        };

        complete();
        assertEquals(List.of("stopped/"), jobs());
        assertEquals(List.of(), items());

        answer = LatestPickIntegrationTest::groupByItem;
        complete();
        assertEquals(List.of("stopped/", "succeeded/"), jobs());
        assertEquals(1, items().size());
    }

    @Test
    @DisplayName("고르는 중에 건이 종료되면 결과를 남기지 않는다")
    void discardsResultWhenHandoverCloses() {
        addPaymentDay();
        answer = request -> {
            closeJobRepository.stopOthers(company, handover);
            return groupByItem(request);
        };

        complete();

        assertEquals(List.of("stopped/"), jobs());
        assertEquals(List.of(), items());
        assertEquals(0, count("ai_calls where handover_id = ?", handover));
    }

    @Test
    @DisplayName("서버가 도중에 멈춘 작업을 이어받고, 세 번 멈췄으면 실패로 끝낸다")
    void takesOverStoppedServerJob() {
        addPaymentDay();
        materialRoundService.settle(company, handover);
        String stopped = "update jobs set status = 'running', attempts = ?, lease_token = gen_random_uuid(),"
                + " lease_expires_at = now() - interval '1 second' where handover_id = ? and kind = 'latest_pick'";
        jdbc.update(stopped, 3, handover);
        assertTrue(latestPickWorker.runNext());
        assertEquals(List.of("failed/PROCESS_INTERRUPTED"), jobs());

        jdbc.update(stopped + " and finished_at is not null", 1, handover);
        jdbc.update("update jobs set finished_at = null, error_code = null where handover_id = ?", handover);
        assertTrue(latestPickWorker.runNext());
        assertEquals(List.of("succeeded/"), jobs());
    }

    @Test
    @DisplayName("예약 작업이 기다리는 작업을 처리한다")
    void schedulerRunsWaitingJobs() throws Exception {
        addPaymentDay();
        materialRoundService.settle(company, handover);

        latestPickScheduler.tick();
        for (int i = 0; i < 100 && !jobs().equals(List.of("succeeded/")); i++) Thread.sleep(50);

        assertEquals(List.of("succeeded/"), jobs());
    }

    // ---- 도우미 ----

    // 항목 이름이 같으면 한 묶음으로 답한다
    private static Reply groupByItem(JsonNode request) {
        var valueIds = new LinkedHashMap<String, List<String>>();
        for (JsonNode value : request.path("values")) {
            valueIds.computeIfAbsent(value.path("item").asString(), item -> new ArrayList<>())
                    .add(value.path("valueId").asString());
        }
        List<Map<String, Object>> groups = valueIds.entrySet().stream()
                .map(entry -> Map.<String, Object>of(
                        "label", entry.getKey(), "subject", "", "valueIds", entry.getValue()))
                .toList();

        return new Reply(200, Map.of("groups", groups, "aiCalls", List.of(aiCall())));
    }

    @SuppressWarnings("unchecked")
    private static Reply renamed(Reply reply, String label) {
        var body = (Map<String, Object>) reply.body();
        var groups = ((List<Map<String, Object>>) body.get("groups")).stream()
                .map(group -> {
                    var copy = new HashMap<>(group);
                    copy.put("label", label);
                    return copy;
                })
                .toList();

        return new Reply(200, Map.of("groups", groups, "aiCalls", body.get("aiCalls")));
    }

    private static Map<String, Object> aiCall() {
        var call = new LinkedHashMap<String, Object>(Map.of("callRef", "latest_grouping:1",
                "purpose", "latest_grouping", "model", "test-model", "promptVersion", "test",
                "reasoningSetting", "none",
                "sentAt", "2026-12-29T10:00:00+09:00", "inputTokens", 12, "outputTokens", 3));
        call.putAll(Map.of("cacheReadTokens", 0, "cacheWriteTokens", 0, "costUsd", 0.000002, "totalMs", 5,
                "result", "success", "traceId", "t"));
        call.put("firstTokenMs", null);
        call.put("stopReason", "stop");

        return call;
    }

    private void addPaymentDay() {
        addFact("결제일", "매월 10일", "2026-09-10");
        addFact("결제일", "매월 15일", "2026-11-15");
    }

    private void addFact(String item, String value, String decidedOn) {
        long chunk = insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, ?, '내용', '1쪽') returning id
                """, company, handover, material, chunkCount++);
        facts.add(new DraftFact(UUID.randomUUID().toString(), Long.toString(material), "801", item, value, decidedOn,
                Map.of(), List.of(new Source(Long.toString(chunk), "a.pdf", "1쪽", null, "material"))));
    }

    // AI 초안을 저장한 뒤의 빈 항목
    private void addWorkItem() {
        long question = insert("""
                insert into handover_questions
                    (company_id, handover_id, section_name, section_order, question_text, question_order, is_required)
                values (?, ?, '업무', 1, '절차', 1, true) returning id
                """, company, handover);
        jdbc.update("insert into work_items (company_id, handover_id, question_id) values (?, ?, ?)",
                company, handover, question);
    }

    // 자료를 지우면 조각과 그래프의 값이 함께 없어진다
    private void removeFact(String value) {
        DraftFact removed = facts.stream().filter(fact -> fact.value().equals(value)).findFirst().orElseThrow();
        facts.remove(removed);
        jdbc.update("delete from chunks where id = ?", Long.parseLong(removed.sources().getFirst().chunkId()));
    }

    private void complete() {
        materialRoundService.settle(company, handover);
        assertTrue(latestPickWorker.runNext());
    }

    private void completeAgain() {
        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        complete();
    }

    // 다시 시도할 때까지 기다리는 시간을 건너뛴다
    private void runNow() {
        jdbc.update("update jobs set run_at = now() where handover_id = ? and status = 'waiting'", handover);
        assertTrue(latestPickWorker.runNext());
    }

    // API-028이 확정한 모습
    private void confirm(String label, String value) {
        jdbc.update("""
                update latest_candidates set is_confirmed = true
                where value_text = ? and latest_item_id = (
                    select id from latest_items where handover_id = ? and label = ?
                )
                """, value, handover, label);
        jdbc.update("""
                update latest_items set status = 'confirmed', confirmed_at = now(), confirmed_by = ?
                where handover_id = ? and label = ?
                """, member, handover, label);
    }

    private List<String> jobs() {
        return jdbc.queryForList("select concat(status, '/', error_code) from jobs"
                + " where handover_id = ? and kind = 'latest_pick' order by id", String.class, handover);
    }

    private double delaySeconds() {
        return Objects.requireNonNull(jdbc.queryForObject("select extract(epoch from run_at - now()) from jobs"
                + " where handover_id = ? and kind = 'latest_pick'", Double.class, handover));
    }

    // 항목/상태: 값(날짜). *는 추천한 값, !는 확정한 값
    private List<String> items() {
        return jdbc.queryForList("""
                select concat(i.label, '/', i.status, ': ', string_agg(
                           concat(c.value_text, '(', coalesce(cast(c.decided_on as text), 'null'), ')',
                                  case when c.is_proposed then '*' end,
                                  case when c.is_confirmed then '!' end),
                           ', ' order by c.value_text))
                from latest_items i left join latest_candidates c on c.latest_item_id = i.id
                where i.handover_id = ? group by i.id order by i.id
                """, String.class, handover);
    }

    private List<Long> candidateIds() {
        return jdbc.queryForList("select id from latest_candidates where handover_id = ? order by id",
                Long.class, handover);
    }

    private long count(String from, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject("select count(*) from " + from, Long.class, args));
    }

    private long insert(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args));
    }
}
