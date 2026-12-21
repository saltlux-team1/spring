package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.service.AiServerHttp;
import com.nagalge.domain.evaluation.service.EvalAiClientImpls.HttpGrading;
import com.nagalge.domain.evaluation.service.EvalAiException;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** IAPI-009 호출과 AI 서버 오류 → EvalAiException 변환 (가짜 HTTP 서버로) */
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
        server.createContext("/internal/v1/eval-gradings", exchange -> {
            seen.put("auth", exchange.getRequestHeaders().getFirst("Authorization"));
            seen.put("scope", exchange.getRequestHeaders().getFirst("X-Run-Scope"));
            seen.put("trace", exchange.getRequestHeaders().getFirst("X-Trace-Id"));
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
        });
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
                .containsEntry("trace", "trace-1");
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
}
