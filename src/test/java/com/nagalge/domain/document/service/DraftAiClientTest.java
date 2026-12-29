package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.DraftAiDto.WriteDraft;
import com.nagalge.domain.document.dto.DraftAiDto.Scope;
import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScope;
import com.nagalge.global.security.RunScopes;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DraftAiClientTest {

    @Test
    void sendsEvidenceScopeForTheDraftRun() throws Exception {
        var runScopes = new RunScopes("draft-scope-test-secret");
        var receivedToken = new AtomicReference<String>();
        var receivedTrace = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/drafts", exchange -> {
            try (exchange) {
                receivedToken.set(exchange.getRequestHeaders().getFirst(InternalServiceTokenFilter.RUN_SCOPE_HEADER));
                receivedTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
                exchange.getRequestBody().readAllBytes();
                byte[] body = """
                        {"conversationId":"run-draft-42-draft-9-1","answers":[],"aiCalls":[
                          {"callRef":"c1","purpose":"draft","model":"model","promptVersion":"draft-1",
                           "reasoningSetting":"none","sentAt":"2026-12-29T04:00:00Z","inputTokens":1300,
                           "outputTokens":90,"cacheReadTokens":0,"cacheWriteTokens":0,"costUsd":0.006,
                           "firstTokenMs":null,"totalMs":3200,"result":"success","stopReason":null,
                           "traceId":"draft-9-1"}
                        ]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new DraftAiClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-backend-token", Duration.ofSeconds(3), runScopes);
            var request = new WriteDraft(new Scope("17", "42"), List.of(), List.of());

            var response = client.writeDraft(request, "draft-9-1");
            var scope = runScopes.verify(receivedToken.get());

            assertEquals("draft-9-1", receivedTrace.get());
            assertEquals("c1", response.aiCalls().getFirst().callRef());
            assertEquals(1300, response.aiCalls().getFirst().inputTokens());
            assertEquals(List.of(), response.toolCalls());    // 목록이 빠져도 null이 아니다
            assertNotNull(scope);
            assertEquals("0", scope.documentId());
            assertTrue(scope.allows(RunScope.FIND_EVIDENCE, "17", "42", response.conversationId()));
            assertFalse(scope.allows(RunScope.FIND_EVIDENCE, "17", "42", "run-draft-42-draft-9-2"));
        } finally {
            server.stop(0);
        }
    }
}
