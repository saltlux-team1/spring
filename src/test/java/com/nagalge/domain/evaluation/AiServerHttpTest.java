package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.service.AiServerHttp;
import com.nagalge.domain.evaluation.service.EvalAiClientImpls.HttpBetabotAnswers;
import com.nagalge.domain.evaluation.service.EvalAiClientImpls.HttpGrading;
import com.nagalge.domain.evaluation.service.EvalAiClientImpls.HttpRecording;
import com.nagalge.domain.evaluation.service.EvalAiException;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository;
import com.nagalge.global.security.RunScope;
import com.nagalge.global.security.RunScopes;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** IAPI-007·009·010 호출과 AI 서버 오류 → EvalAiException 변환 (가짜 HTTP 서버로) */
class AiServerHttpTest {
    private static final Call CALL = new Call(new Scope("1", "2"), "scope-token", "trace-1");
    private static final GradeRequest REQUEST = new GradeRequest(new Scope("1", "2"), "61", "9001", "질문",
            "기대 답", List.of("사실 1"), List.of(), "답");

    private final ObjectMapper json = JsonMapper.builder().build();
    private final Map<String, String> seen = new ConcurrentHashMap<>();
    private HttpServer server;
    private volatile int status;
    private volatile String body;
    private volatile long delayMs;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        com.sun.net.httpserver.HttpHandler handler = exchange -> {
            seen.put("auth", exchange.getRequestHeaders().getFirst("Authorization"));
            seen.put("scope", exchange.getRequestHeaders().getFirst("X-Run-Scope"));
            seen.put("trace", exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            seen.put("upgrade", String.valueOf(exchange.getRequestHeaders().getFirst("Upgrade")));
            seen.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ignored) {
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
        server.createContext("/internal/v1/beta-answers", handler);
        server.createContext("/internal/v1/eval-gradings", handler);
        server.createContext("/internal/v1/eval-records", handler);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private HttpGrading grading(String token, int readTimeoutMs) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        return new HttpGrading(new AiServerHttp(url, token, 1000, readTimeoutMs, json));
    }

    private HttpRecording recording() {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        return new HttpRecording(new AiServerHttp(url, "secret", 1000, 2000, json));
    }

    private EvalAiException failure(HttpGrading client) {
        return catchThrowableOfType(EvalAiException.class, () -> client.grade(CALL, REQUEST));
    }

    @Test
    @DisplayName("머리글과 camelCase 본문을 보내고 채점 결과를 읽는다")
    void grades() {
        status = 200;
        body = """
                {"factJudgements":[{"kind":"required","fact":"사실 1","verdict":"correct"}],"score":4,
                 "aiCalls":[{"callRef":"eval-grading:9001:1","purpose":"eval_grading","model":"m",
                 "promptVersion":"v1","reasoningSetting":"none","sentAt":"2026-12-21T01:00:00Z",
                 "inputTokens":10,"outputTokens":5,"cacheReadTokens":0,"cacheWriteTokens":0,"costUsd":0.0012,
                 "firstTokenMs":null,"totalMs":800,"result":"success","stopReason":"stop","traceId":"trace-1"}]}""";

        Grade grade = grading("secret", 2000).grade(CALL, REQUEST);

        assertThat(grade.score()).isEqualTo(4);
        assertThat(grade.factJudgements()).containsExactly(new FactJudgement("required", "사실 1", "correct"));
        assertThat(grade.aiCalls().getFirst().costUsd()).isEqualByComparingTo("0.0012");
        assertThat(seen).containsEntry("auth", "Bearer secret").containsEntry("scope", "scope-token")
                .containsEntry("trace", "trace-1").containsEntry("upgrade", "null");
        assertThat(seen.get("body")).contains("\"resultId\":\"9001\"", "\"requiredFacts\":[\"사실 1\"]");
    }

    @Test
    @DisplayName("인증·설정 오류는 실행 전체 실패, 제공사 한도는 문항 오류(재시도 가능)")
    void errors() {
        status = 401;
        body = "{\"businessCode\":\"SERVICE_UNAUTHORIZED\",\"retryable\":false}";
        EvalAiException e = failure(grading("secret", 2000));
        assertThat(e.code()).isEqualTo("SERVICE_UNAUTHORIZED");
        assertThat(e.fatal()).isTrue();

        status = 503;
        body = "{\"businessCode\":\"AI_PROVIDER_LIMIT\",\"retryable\":true}";
        e = failure(grading("secret", 2000));
        assertThat(e.code()).isEqualTo("AI_PROVIDER_LIMIT");
        assertThat(e.fatal()).isFalse();
        assertThat(e.retryable()).isTrue();

        status = 404;
        body = "not json";
        e = failure(grading("secret", 2000));
        assertThat(e.code()).isEqualTo("NOT_FOUND");
        assertThat(e.fatal()).isTrue();

        status = 200;
        body = "{\"factJudgements\":[],\"score\":9,\"aiCalls\":[]}";
        assertThat(failure(grading("secret", 2000)).code()).isEqualTo("AI_OUTPUT_INVALID");
    }

    @Test
    @DisplayName("응답이 늦으면 AI_TIMEOUT, 토큰 설정이 없으면 부르지 않고 실행 전체 실패")
    void timeoutAndToken() {
        status = 200;
        body = "{}";
        delayMs = 1500;
        EvalAiException e = failure(grading("secret", 300));
        assertThat(e.code()).isEqualTo("AI_TIMEOUT");
        assertThat(e.retryable()).isTrue();

        seen.clear();
        e = failure(grading("", 2000));
        assertThat(e.code()).isEqualTo("SERVICE_UNAUTHORIZED");
        assertThat(e.fatal()).isTrue();
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName("서버를 끄느라 중단되면 문항 오류(EvalAiException)로 바꾸지 않고 중단 표시를 남긴다")
    void interrupted() {
        status = 200;
        body = "{}";
        delayMs = 500;
        Thread.currentThread().interrupt();

        Throwable thrown = catchThrowable(() -> grading("secret", 2000).grade(CALL, REQUEST));

        assertThat(Thread.interrupted()).isTrue();   // 다음 테스트에 남지 않게 지우면서 확인한다
        assertThat(thrown).isInstanceOf(IllegalStateException.class).isNotInstanceOf(EvalAiException.class);
    }

    private static final AnswerRequest ASK = new AnswerRequest(new Scope("1", "2"), "질문", "graph");

    private final RunScopes runScopes = new RunScopes("test-secret");
    private final BetabotMessageRepository betabotMessageRepository = mock(BetabotMessageRepository.class);

    private HttpBetabotAnswers betabot() {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        var http = new AiServerHttp(url, "secret", 1000, 2000, json);
        return new HttpBetabotAnswers(http, runScopes, betabotMessageRepository);
    }

    private EvalAiException betabotFailure(AnswerRequest request) {
        return catchThrowableOfType(EvalAiException.class, () -> betabot().answer(CALL, request));
    }

    @Test
    @DisplayName("IAPI-007: 승인본 범위로 서명해 묻고, 위치 없는 근거도 순위 자리를 지킨다")
    void answers() throws Exception {
        when(betabotMessageRepository.findLatestDocumentId(1L, 2L)).thenReturn(Optional.of(30L));
        status = 200;
        body = """
                {"conversationId":"run-beta-2-trace-1","verdict":"answered","answer":"사용 전날",
                 "evidence":[{"kind":"chunk","id":"7"}],"conflicts":[],"toolCalls":[],"aiCalls":[],
                 "retrievedEvidence":[{"docId":null,"startChar":null,"endChar":null},
                                      {"docId":"4101","startChar":120,"endChar":155}]}""";

        Answer answer = betabot().answer(CALL, ASK);

        assertThat(answer.answer()).isEqualTo("사용 전날");
        assertThat(answer.evidence()).containsExactly(new Span(null, null, null), new Span("4101", 120, 155));
        assertThat(json.readTree(seen.get("body"))).isEqualTo(json.readTree(
                "{\"scope\":{\"companyId\":\"1\",\"handoverId\":\"2\"},\"question\":\"질문\",\"history\":[]}"));
        assertThat(runScopes.verify(seen.get("scope"))).isEqualTo(
                new RunScope(RunScope.FIND_APPROVED_EVIDENCE, "1", "2", "30", "run-beta-2-trace-1"));
    }

    @Test
    @DisplayName("IAPI-007: 모름과 업무 밖은 채점할 글로 바꾸고, 모르는 판정은 AI_OUTPUT_INVALID")
    void unanswered() {
        when(betabotMessageRepository.findLatestDocumentId(1L, 2L)).thenReturn(Optional.of(30L));
        status = 200;
        body = """
                {"verdict":"unknown","answer":null,"aiCalls":[],
                 "retrievedEvidence":[{"docId":"4101","startChar":0,"endChar":9}]}""";
        Answer unknown = betabot().answer(CALL, ASK);
        assertThat(unknown.answer()).isEqualTo("문서에서 답을 찾을 수 없습니다.");
        assertThat(unknown.evidence()).containsExactly(new Span("4101", 0, 9));

        body = "{\"verdict\":\"out_of_scope\",\"answer\":null,\"aiCalls\":[],\"retrievedEvidence\":[]}";
        assertThat(betabot().answer(CALL, ASK).answer()).isNotBlank();

        body = "{\"verdict\":\"other\",\"answer\":null,\"aiCalls\":[],\"retrievedEvidence\":[]}";
        EvalAiException e = betabotFailure(ASK);
        assertThat(e.code()).isEqualTo("AI_OUTPUT_INVALID");
        assertThat(e.fatal()).isFalse();
    }

    @Test
    @DisplayName("IAPI-007: 승인본 없음, vector 검색, 검색 목록 없음, 종료된 건은 실행 전체 실패")
    void betabotFatal() {
        when(betabotMessageRepository.findLatestDocumentId(1L, 2L)).thenReturn(Optional.empty());
        EvalAiException e = betabotFailure(ASK);
        assertThat(e.code()).isEqualTo("AI_PROVIDER_UNCONFIGURED");
        assertThat(e.fatal()).isTrue();

        e = betabotFailure(new AnswerRequest(new Scope("1", "2"), "질문", "vector"));
        assertThat(e.code()).isEqualTo("AI_PROVIDER_UNCONFIGURED");
        assertThat(e.fatal()).isTrue();
        assertThat(seen).isEmpty();

        when(betabotMessageRepository.findLatestDocumentId(1L, 2L)).thenReturn(Optional.of(30L));
        status = 200;
        body = "{\"verdict\":\"answered\",\"answer\":\"답\",\"evidence\":[],\"aiCalls\":[]}";
        e = betabotFailure(ASK);
        assertThat(e.code()).isEqualTo("AI_OUTPUT_INVALID");
        assertThat(e.fatal()).isTrue();

        status = 409;
        body = "{\"businessCode\":\"HANDOVER_UNAVAILABLE\",\"retryable\":false}";
        assertThat(betabotFailure(ASK).fatal()).isTrue();
    }

    private static final UUID RECORD_ID = UUID.fromString("0f8b2c1e-4a8e-4c1f-9d55-2b6f8e1a7c30");
    private static final RecordRequest RECORD = new RecordRequest(new Scope("1", "2"), "61", RECORD_ID, "test",
            "graph", OffsetDateTime.parse("2026-12-14T10:00:00+09:00"),
            List.of(new ModeSummary("graph", null, null, null, null, 0, 1, new BigDecimal("0.000000"))),
            List.of(new RecordItem("9002", "graph", "질문", "기대 답", null, "error", null, List.of(),
                    List.of(new Span("d1", 0, 10)), List.of())));

    @Test
    @DisplayName("IAPI-010: recordId·snake_case 근거 위치·null 칸을 그대로 보내고 LangSmith 주소를 읽는다")
    void records() {
        status = 200;
        body = "{\"url\":\"https://smith.langchain.com/r/1\"}";

        Recorded recorded = recording().record(CALL, RECORD);

        assertThat(recorded.url()).isEqualTo("https://smith.langchain.com/r/1");
        assertThat(seen.get("body")).contains("\"recordId\":\"" + RECORD_ID + "\"",
                "\"startedAt\":\"2026-12-14T10:00:00+09:00\"", "\"recallAt5\":null", "\"answer\":null",
                "\"score\":null", "\"evidenceSpans\":[{\"doc_id\":\"d1\",\"start_char\":0,\"end_char\":10}]");
    }

    @Test
    @DisplayName("IAPI-010: LangSmith 오류는 그 코드 그대로(재시도 가능), 주소가 비면 AI_OUTPUT_INVALID")
    void recordErrors() {
        status = 503;
        body = "{\"businessCode\":\"LANGSMITH_UNAVAILABLE\",\"retryable\":true}";
        EvalAiException e = catchThrowableOfType(EvalAiException.class, () -> recording().record(CALL, RECORD));
        assertThat(e.code()).isEqualTo("LANGSMITH_UNAVAILABLE");
        assertThat(e.retryable()).isTrue();

        status = 409;
        body = "{\"businessCode\":\"IDEMPOTENCY_CONFLICT\",\"retryable\":false}";
        e = catchThrowableOfType(EvalAiException.class, () -> recording().record(CALL, RECORD));
        assertThat(e.code()).isEqualTo("IDEMPOTENCY_CONFLICT");

        status = 200;
        body = "{\"url\":\" \"}";
        e = catchThrowableOfType(EvalAiException.class, () -> recording().record(CALL, RECORD));
        assertThat(e.code()).isEqualTo("AI_OUTPUT_INVALID");
    }
}
