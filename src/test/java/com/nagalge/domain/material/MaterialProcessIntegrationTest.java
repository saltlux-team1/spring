package com.nagalge.domain.material;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.repository.AuditRepository;
import com.nagalge.domain.handover.service.CasePurge;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.domain.material.service.MaterialGraphExtractor;
import com.nagalge.domain.material.service.MaterialProcessScheduler;
import com.nagalge.domain.material.service.MaterialProcessWorker;
import com.nagalge.domain.material.service.storage.OriginalCleaner;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;
import com.sun.net.httpserver.HttpServer;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

// JOB-02 자료 처리. AI 서버와 kordoc은 같은 모양으로 답하는 가짜를 쓴다
@SpringBootTest
@AutoConfigureMockMvc
class MaterialProcessIntegrationTest {
    private static final HttpServer AI = server();
    private static final Path DIR = directory();
    private static final List<String> SENT = Collections.synchronizedList(new ArrayList<>());
    private static volatile Function<JsonNode, Reply> answer;

    record Reply(int status, Object body) {}

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired NotificationService notifications;
    @Autowired HandoverService cases;
    @Autowired CasePurge purge;
    @Autowired MaterialProcessWorker worker;
    @Autowired MaterialProcessScheduler scheduler;
    @Autowired OriginalCleaner originals;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    @MockitoBean MaterialGraphExtractor graph;
    @MockitoSpyBean AuditRepository audits;
    private final String base = "/api/v1";
    private Member owner;
    private Cookie cookie, writer;
    private String suffix, path;
    private long id;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("nagalge.ai.base-url", () -> "http://127.0.0.1:" + AI.getAddress().getPort());
        registry.add("nagalge.internal.backend-service-token", () -> "test-token");
        registry.add("nagalge.material.enabled", () -> "true");
        registry.add("nagalge.material.poll-interval", () -> "1h"); // 테스트가 직접 한 건씩 돌린다
        registry.add("nagalge.material.delete-originals", () -> "true");
        registry.add("nagalge.storage.dir", () -> DIR.resolve("materials").toString());
        // 받은 파일의 내용을 그대로 kordoc 결과로 내보낸다
        registry.add("nagalge.kordoc.node", () -> System.getenv().getOrDefault("TEST_KORDOC_SHELL", "/bin/sh"));
        registry.add("nagalge.kordoc.cli", () -> DIR.resolve("kordoc.sh").toString());
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var mapper = new tools.jackson.databind.json.JsonMapper();
            server.createContext("/internal/v1/embeddings", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                SENT.add(body);
                boolean headers = "Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && exchange.getRequestHeaders().getFirst("X-Run-Scope") != null
                        && exchange.getRequestHeaders().getFirst("X-Trace-Id") != null;
                Reply reply = headers ? answer.apply(mapper.readTree(body)) : new Reply(401, Map.of());
                byte[] bytes = mapper.writeValueAsBytes(reply.body());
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

    private static Path directory() {
        try {
            Path dir = Files.createTempDirectory("nagalge-process-test");
            Files.writeString(dir.resolve("kordoc.sh"), "cat \"$1\"");
            return dir;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() throws IOException {
        AI.stop(0);
        org.springframework.util.FileSystemUtils.deleteRecursively(DIR);
    }

    @BeforeEach
    void setup() throws Exception {
        // 다른 테스트가 남긴 작업은 가져오지 않는다
        jdbc.update("update jobs set run_at = 'infinity' where kind = 'material_process' and finished_at is null");
        SENT.clear();
        answer = MaterialProcessIntegrationTest::embeddings;
        suffix = UUID.randomUUID().toString();
        owner = accounts.create("owner" + suffix + "@example.org", companies.save(new Member.Company("회사")), "test");
        owner.grant("company_admin");
        owner.grant("supervisor");
        owner = members.save(owner);
        cookie = mvc.perform(post(base + "/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", owner.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        String body = """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"a%s@example.org","role":"predecessor"},
                "successor":{"email":"b%s@example.org"}}
                """.formatted(suffix, suffix);
        id = Long.parseLong(field(mvc.perform(post(base + "/handovers").cookie(cookie).contentType("application/json")
                .content(body).header("Idempotency-Key", UUID.randomUUID())).andExpect(status().isCreated()), "/handover/id"));
        path = base + "/handovers/" + id;
        writer = signup("a");
    }

    // ---- 도우미 ----

    private static Reply embeddings(JsonNode request) {
        var vectors = new ArrayList<Map<String, Object>>();
        for (JsonNode input : request.path("inputs")) {
            float[] vector = new float[3072];
            vector[0] = 1;
            vectors.add(Map.of("ref", input.path("ref").asString(), "vector", vector));
        }
        var call = new LinkedHashMap<String, Object>(Map.of("callRef", "embedding:1", "purpose", "embedding",
                "model", "text-embedding-3-large", "promptVersion", "none", "reasoningSetting", "none",
                "sentAt", "2026-12-23T10:00:00+09:00", "inputTokens", 12, "outputTokens", 0));
        call.putAll(Map.of("cacheReadTokens", 0, "cacheWriteTokens", 0, "costUsd", 0.000002, "totalMs", 5,
                "result", "success", "traceId", "t"));
        call.put("firstTokenMs", null);
        call.put("stopReason", null);
        return new Reply(200, Map.of("model", "text-embedding-3-large", "dimension", 3072, "vectors", vectors,
                "aiCalls", List.of(call)));
    }

    private static Reply unavailable(JsonNode request) {
        return new Reply(503, Map.of("businessCode", "AI_UNAVAILABLE", "retryable", true));
    }

    private String field(ResultActions result, String pointer) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).at(pointer).asString();
    }

    private Cookie signup(String who) throws Exception {
        notifications.deliver();
        String token = mockingDetails(mail).getInvocations().stream()
                .map(i -> (Notification.Mail) i.getArgument(0))
                .filter(m -> m.to().equals(who + suffix + "@example.org") && m.kind().equals("invitation"))
                .findFirst().orElseThrow().content().split("/invitations/")[1];
        return mvc.perform(post(base + "/invitations/" + token + "/signup").contentType("application/json")
                        .content("{\"password\":\"test\",\"passwordConfirm\":\"test\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long upload(String name, String content) throws Exception {
        return Long.parseLong(field(mvc.perform(multipart(path + "/materials")
                        .file(new MockMultipartFile("files", name, "application/octet-stream", content.getBytes()))
                        .cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(jsonPath("$.results[0].outcome").value("accepted")), "/results/0/materialId"));
    }

    private void finish() throws Exception {
        mvc.perform(post(path + "/collection/finish").cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isAccepted());
    }

    private ResultActions retry(Cookie who, long material, UUID key) throws Exception {
        return mvc.perform(post(path + "/materials/" + material + "/retry").cookie(who).header("Idempotency-Key", key));
    }

    private void runAll() {
        while (worker.runNext()) { }
    }

    // 다시 시도할 때까지 기다리는 시간을 건너뛴다
    private void runAllNow() {
        jdbc.update("update jobs set run_at = now() where handover_id = ? and status = 'waiting'", id);
        runAll();
    }

    private String state(long material) {
        return jdbc.queryForObject("select concat_ws('/', status, failure_code) from handover_materials where id = ?",
                String.class, material);
    }

    private String caseStatus() {
        return jdbc.queryForObject("select material_status from handovers where id = ?", String.class, id);
    }

    private Map<String, Object> job(long material) {
        return jdbc.queryForMap("select * from jobs where kind = 'material_process' and target_id = ?", material);
    }

    private long count(String from, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject("select count(*) from " + from, Long.class, args));
    }

    private long deletions(long material) {
        return count("audit_logs where action = 'deleted' and target_type = 'material' and target_id = ?"
                + " and actor_member_id is null", material);
    }

    private Path original(long material) {
        return DIR.resolve("materials").resolve(Objects.requireNonNull(jdbc.queryForObject(
                "select storage_path from handover_materials where id = ?", String.class, material)));
    }

    private static String pdf(String text) {
        return """
                {"success":true,"fileType":"pdf","blocks":[{"type":"paragraph","text":"%s","pageNumber":3}],
                 "metadata":{"modifiedAt":"2026-11-01T09:00:00+09:00"}}""".formatted(text);
    }

    // ---- 테스트 ----

    @Test
    @DisplayName("파일을 읽고 가려 색인한 뒤 원본을 지운다")
    void processesFilesAndDeletesOnlyMaskedOriginals() throws Exception {
        long html = upload("안내.html", "<p>한빛상사 담당 010-1234-5678, 단가 1,200원</p>");
        long pdf = upload("정산.pdf", pdf("매달 25일 정산, 문의 kim@hanbit.co.kr"));
        long empty = upload("빈.pdf", "{\"success\":true,\"fileType\":\"pdf\",\"blocks\":[]}");
        Path file = original(html);
        finish();
        runAll();

        for (long material : List.of(html, pdf, empty)) {
            assertEquals("succeeded", state(material));
            assertEquals(1, deletions(material));
        }
        assertEquals("completed", caseStatus());
        assertFalse(Files.exists(file));
        assertEquals("한빛상사 담당 [전화번호], 단가 1,200원",
                jdbc.queryForObject("select content from chunks where material_id = ?", String.class, html));
        assertEquals("3쪽", jdbc.queryForObject("select location from chunks where material_id = ?", String.class, pdf));
        assertEquals(0, count("chunks where material_id = ?", empty));
        assertEquals(2, count("chunks where handover_id = ? and embedding is not null", id));
        assertEquals(2, count("ai_calls where handover_id = ? and cost_usd > 0", id));
        assertEquals(1, count("handover_materials where id = ? and file_dated_at = '2026-11-01T09:00:00+09:00'", pdf));
        // 가리기 전 글은 밖으로 나가지 않는다. 글자가 없는 파일은 AI 서버를 부르지 않는다
        assertEquals(2, SENT.size());
        assertFalse(SENT.toString().contains("010-1234-5678") || SENT.toString().contains("kim@hanbit"));
        verify(graph, times(2)).extract(argThat(job -> job.handoverId() == id), any());
        mvc.perform(get(path + "/materials").cookie(writer))
                .andExpect(jsonPath("$.materialStatus").value("completed"))
                .andExpect(jsonPath("$.items[0].originalDeleted").value(true));
    }

    @Test
    @DisplayName("거듭 실패한 파일은 원본을 남기고, C도 다시 처리할 수 있다")
    void failedFileKeepsOriginalAndSupervisorCanRetryIt() throws Exception {
        long good = upload("a.html", "<p>정상 파일</p>");
        long bad = upload("b.html", "<p>임베딩 실패</p>");
        answer = r -> r.toString().contains("임베딩 실패") ? unavailable(r) : embeddings(r);
        finish();
        runAll();
        // 기다리는 동안에는 실패로 보이지 않는다
        assertEquals("waiting", job(bad).get("status"));
        assertNull(job(bad).get("error_code"));
        assertTrue(jdbc.queryForObject("select run_at between now() + interval '20 seconds' and now() + interval '30 seconds'"
                + " from jobs where target_id = ? and kind = 'material_process'", Boolean.class, bad));
        assertEquals("processing", caseStatus());
        retry(writer, bad, UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));

        runAllNow();
        assertTrue(jdbc.queryForObject("select run_at > now() + interval '100 seconds' from jobs"
                + " where target_id = ? and kind = 'material_process'", Boolean.class, bad));
        runAllNow();
        assertEquals("succeeded", state(good));
        assertEquals("failed/AI_UNAVAILABLE", state(bad));
        assertEquals("AI_UNAVAILABLE", job(bad).get("error_code"));
        assertEquals("failed", caseStatus());
        assertTrue(Files.exists(original(bad)));
        assertEquals(1, deletions(good));
        assertEquals(0, deletions(bad));
        assertEquals(0, count("chunks where material_id = ?", bad));

        // C는 직접 작성으로 바꾸기 전에도 다시 시도할 수 있다. 후임자는 못 한다
        retry(signup("b"), bad, UUID.randomUUID()).andExpect(status().isForbidden());
        retry(writer, good, UUID.randomUUID()).andExpect(status().isConflict());
        retry(writer, 999999999L, UUID.randomUUID()).andExpect(status().isNotFound());
        UUID key = UUID.randomUUID();
        for (int i = 0; i < 2; i++)
            retry(cookie, bad, key).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.materialStatus").value("processing"));
        retry(writer, bad, UUID.randomUUID()).andExpect(status().isAccepted());
        // 키는 경로마다 따로 센다. 다른 파일에 같은 키를 쓰면 새 요청이라 파일 상태로 판단한다
        retry(cookie, good, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));
        assertEquals(1, count("jobs where kind = 'material_process' and target_id = ?", bad));
        assertEquals("processing", caseStatus());

        answer = MaterialProcessIntegrationTest::embeddings;
        runAll();
        assertEquals("succeeded", state(bad));
        assertNull(job(bad).get("error_code"));
        assertEquals("completed", caseStatus());
        assertEquals(1, deletions(bad));
    }

    @Test
    @DisplayName("읽을 수 없는 파일은 바로 실패하고, 새 파일로 바꾸면 회차가 완료된다")
    void brokenFileFailsAtOnceAndReplacementClearsIt() throws Exception {
        long broken = upload("a.pdf", "{\"success\":false,\"code\":\"ENCRYPTED\"}");
        finish();
        runAll();
        assertEquals("failed/PARSE_FAILED", state(broken));
        assertEquals(1, job(broken).get("attempts"));
        assertEquals("failed", caseStatus());

        mvc.perform(multipart(path + "/materials")
                        .file(new MockMultipartFile("files", "b.pdf", "application/pdf", pdf("고친 파일").getBytes()))
                        .part(new org.springframework.mock.web.MockPart("replacesMaterialId",
                                Long.toString(broken).getBytes()))
                        .cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"));
        finish();
        runAll();
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("임베딩이 도중에 실패하면 남은 조각부터 이어서 한다")
    void continuesFromUnfinishedChunksWithSameIds() throws Exception {
        var text = new StringBuilder();
        for (int i = 0; i < 60; i++) text.append("<p>").append(i).append("번 문단 ").append("가나다 ".repeat(190)).append("</p>");
        long material = upload("긴글.html", text.toString());
        // 첫 묶음은 되고 두 번째 묶음에서 실패한다
        answer = r -> SENT.size() == 1 ? embeddings(r) : unavailable(r);
        finish();
        runAll();
        var ids = jdbc.queryForList("select id from chunks where material_id = ? order by chunk_no", Long.class, material);
        assertTrue(ids.size() > 50);
        assertEquals(50, count("chunks where material_id = ? and embedding is not null", material));

        SENT.clear();
        answer = MaterialProcessIntegrationTest::embeddings;
        runAllNow();
        assertEquals("succeeded", state(material));
        assertEquals(1, SENT.size());
        assertEquals(ids.size() - 50, json.readTree(SENT.getFirst()).path("inputs").size());
        assertEquals(ids, jdbc.queryForList("select id from chunks where material_id = ? order by chunk_no",
                Long.class, material));
    }

    @Test
    @DisplayName("스케줄러가 기다리는 파일을 따로 만든 스레드에서 처리한다")
    void schedulerProcessesWaitingFilesOnItsOwnThread() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        finish();
        scheduler.tick();
        for (int i = 0; i < 100 && !state(material).equals("succeeded"); i++) Thread.sleep(50);
        assertEquals("succeeded", state(material));
    }

    @Test
    @DisplayName("크기가 다른 벡터는 저장하지 않고 다시 시도한다")
    void rejectsVectorsOfWrongSize() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        answer = r -> new Reply(200, Map.of("model", "m", "dimension", 2, "aiCalls", List.of(), "vectors",
                List.of(Map.of("ref", r.at("/inputs/0/ref").asString(), "vector", List.of(1, 2)))));
        finish();
        runAll();
        assertEquals("waiting", job(material).get("status"));
        assertEquals(0, count("chunks where material_id = ? and embedding is not null", material));
    }

    @Test
    @DisplayName("처리 도중 건이 종료되면 아무것도 남기지 않는다")
    void keepsNothingWhenHandoverClosesDuringProcessing() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        finish();
        answer = r -> {
            try {
                mvc.perform(delete(path).cookie(cookie).header("Idempotency-Key", UUID.randomUUID()))
                        .andExpect(status().is2xxSuccessful());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return embeddings(r);
        };
        runAll();
        assertEquals(1, SENT.size());
        // 종료한 뒤 도착한 결과는 저장하지 않고 작업도 다시 하지 않는다
        assertEquals(0, count("ai_calls where handover_id = ?", id));
        assertEquals(0, count("chunks where handover_id = ? and embedding is not null", id));
        assertEquals(1, count("jobs where handover_id = ? and kind = 'material_process' and status = 'stopped'", id));

        // 남은 행과 원본은 삭제 작업(JOB-09)이 지운다
        purge.purge(owner.company.id(), String.valueOf(id), "before_approval");
        for (String table : List.of("chunks", "jobs", "ai_calls", "handover_materials"))
            assertEquals(0, count(table + " where handover_id = ?", id), table);
        assertEquals(0, deletions(material));
        assertFalse(Files.exists(DIR.resolve("materials/" + owner.company.id() + "/" + id)));
    }

    @Test
    @DisplayName("처리 도중 올린 파일은 다음 회차까지 기다린다")
    void uploadDuringProcessingWaitsForNextRound() throws Exception {
        long first = upload("a.html", "<p>글</p>");
        finish();
        long later = upload("b.html", "<p>나중 글</p>");
        runAll();
        assertEquals("succeeded", state(first));
        assertEquals("pending", state(later));
        assertEquals("collecting", caseStatus());
        finish();
        runAll();
        assertEquals("completed", caseStatus());
    }

    @Test
    @DisplayName("감사 기록을 남기지 못하면 다음에 원본 삭제를 마무리한다")
    void auditFailureLeavesDeletionUnfinishedUntilNextTry() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        finish();
        doThrow(new DataAccessResourceFailureException("감사 저장 실패")).when(audits)
                .saveAndFlush(any());
        runAll();
        assertEquals("succeeded", state(material));
        assertEquals(1, count("handover_materials where id = ? and original_deleted_at is null"
                + " and storage_path is not null", material));
        reset(audits);
        for (int i = 0; i < 2; i++) ReflectionTestUtils.invokeMethod(originals, "cleanLeft");
        assertEquals(1, deletions(material));
        assertEquals(1, count("handover_materials where id = ? and original_deleted_at is not null"
                + " and storage_path is null", material));
    }

    @Test
    @DisplayName("그래프를 뽑지 않은 자료의 원본은 지우지 않는다")
    void keepsOriginalsProcessedWithoutGraph() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        jdbc.update("update handover_materials set status = 'succeeded' where id = ?", material);
        jdbc.update("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key,
                                  payload, finished_at)
                values (?, ?, 'material_process', 'succeeded', 'material', ?, gen_random_uuid(), ?,
                        '{"graphExtracted": false}', now())
                """, Long.valueOf(owner.company.id()), id, material, "no-graph/" + material);
        ReflectionTestUtils.invokeMethod(originals, "cleanLeft");
        assertTrue(Files.exists(original(material)));
        assertEquals(0, deletions(material));
    }

    @Test
    @DisplayName("멈춘 작업을 이어받고, 세 번 시도했으면 실패로 끝낸다")
    void takesOverStoppedJobAndGivesUpAfterThreeAttempts() throws Exception {
        long material = upload("a.html", "<p>글</p>");
        finish();
        // 처리하던 서버가 꺼졌다. 맡은 시간이 남았으면 가져오지 않는다
        String stopped = "update jobs set status = 'running', attempts = ?, lease_token = gen_random_uuid(),"
                + " lease_expires_at = now() + cast(? as interval) where kind = 'material_process' and target_id = ?";
        jdbc.update(stopped, 1, "1 minute", material);
        assertFalse(worker.runNext());
        jdbc.update(stopped, 3, "-1 second", material);
        runAll();
        assertEquals("failed/PROCESS_INTERRUPTED", state(material));
        retry(writer, material, UUID.randomUUID()).andExpect(status().isAccepted());
        jdbc.update(stopped, 1, "-1 second", material);
        runAll();
        assertEquals("succeeded", state(material));
        assertEquals("completed", caseStatus());
    }
}
