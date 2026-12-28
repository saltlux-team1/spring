package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;

import com.nagalge.domain.handover.service.*;
import com.nagalge.global.security.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

class TraceDeletionClientTest {
    private final RunScopes scopes = new RunScopes("trace-test-secret");
    private final AtomicReference<com.sun.net.httpserver.Headers> headers = new AtomicReference<>();
    private final AtomicReference<String> sent = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String reply = "{\"deletedCount\":3}";
    private volatile long delayMs;
    private HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/trace-deletions", exchange -> {
            try (exchange) {
                headers.set(exchange.getRequestHeaders());
                sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (delayMs > 0) Thread.sleep(delayMs);
                byte[] body = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private TraceDeletionClient client(String token) {
        return new TraceDeletionClient("http://127.0.0.1:" + server.getAddress().getPort(), token,
                Duration.ofMillis(500), scopes, JsonMapper.builder().build());
    }

    private TraceDeletionException failure(String token) {
        return assertThrows(TraceDeletionException.class, () -> client(token).delete("17", "42", "close-9-1"));
    }

    @Test
    @DisplayName("회사·건 번호와 그 건만 지울 수 있는 토큰을 보낸다")
    void sendsScopedRequest() {
        assertEquals(3, client("token").delete("17", "42", "close-9-1"));

        assertEquals("{\"scope\":{\"companyId\":\"17\",\"handoverId\":\"42\"}}", sent.get());
        assertEquals("Bearer token", headers.get().getFirst("Authorization"));
        assertEquals("close-9-1", headers.get().getFirst("X-Trace-Id"));
        var scope = scopes.verify(headers.get().getFirst(InternalServiceTokenFilter.RUN_SCOPE_HEADER));
        assertTrue(scope.allows(RunScope.DELETE_TRACES, "17", "42", "close-9-1"));
        assertFalse(scope.allows(RunScope.FIND_EVIDENCE, "17", "42", "close-9-1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "503 | {\"businessCode\":\"LANGSMITH_UNAVAILABLE\",\"retryable\":true} | LANGSMITH_UNAVAILABLE | true",
        "504 | {\"businessCode\":\"LANGSMITH_TIMEOUT\",\"retryable\":true} | LANGSMITH_TIMEOUT | true",
        "401 | {\"businessCode\":\"SERVICE_UNAUTHORIZED\",\"retryable\":false} | SERVICE_UNAUTHORIZED | false",
        "500 | {\"businessCode\":\"INTERNAL\",\"retryable\":false} | INTERNAL | false",
        "404 | {\"detail\":\"Not Found\"} | HTTP_404 | false",
        "502 | <html> | HTTP_502 | true",
        "200 | {} | AI_OUTPUT_INVALID | true",
        "200 | <html> | AI_OUTPUT_INVALID | true"})
    @DisplayName("AI 서버 오류 코드와 재시도 여부를 그대로 쓴다")
    void mapsErrors(int code, String body, String expected, boolean retryable) {
        status = code;
        reply = body;
        var e = failure("token");
        assertEquals(expected, e.code());
        assertEquals(retryable, e.retryable());
    }

    @Test
    @DisplayName("응답이 늦거나 연결할 수 없으면 다시 시도할 수 있다")
    void mapsConnectionFailures() {
        delayMs = 1500;
        var slow = failure("token");
        assertEquals("AI_TIMEOUT", slow.code());
        assertTrue(slow.retryable());

        server.stop(0);
        var refused = failure("token");
        assertEquals("AI_UNAVAILABLE", refused.code());
        assertTrue(refused.retryable());
    }

    @Test
    @DisplayName("서비스 토큰이 없으면 부르지 않는다")
    void needsServiceToken() {
        assertFalse(failure("").retryable());
        assertNull(sent.get());
    }
}
