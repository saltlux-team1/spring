package com.nagalge.domain.document.service;

import com.nagalge.domain.document.service.FollowupAiClient.EmptyItem;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupRequest;
import com.nagalge.domain.document.service.FollowupAiClient.Scope;
import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScope;
import com.nagalge.global.security.RunScopes;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class FollowupAiClientTest {

    @Test
    void sendsEmptyItemsAndReadsFillAndAskResults() throws Exception {
        var runScopes = new RunScopes("followup-scope-test-secret");
        var receivedToken = new AtomicReference<String>();
        var receivedBody = new AtomicReference<byte[]>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/followups", exchange -> {
            try (exchange) {
                receivedToken.set(exchange.getRequestHeaders().getFirst(InternalServiceTokenFilter.RUN_SCOPE_HEADER));
                receivedBody.set(exchange.getRequestBody().readAllBytes());
                byte[] body = """
                        {"conversationId":"run-followup-42-followup-9-1","results":[
                          {"workItemId":"101","action":"fill","content":"김민수 대리","sourceChunkIds":["7010"]},
                          {"workItemId":"102","action":"ask","question":"거래처 단가는 얼마인가요?"}
                        ],"aiCalls":[],"toolCalls":[]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new FollowupAiClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-backend-token", Duration.ofSeconds(3), runScopes);
            var request = new FollowupRequest(new Scope("17", "42"),
                    List.of(new EmptyItem("101", "801", "정산 담당자"), new EmptyItem("102", "802", "거래처 단가")),
                    null, List.of());

            var response = client.planFollowups(request, "followup-9-1");

            JsonNode sent = new ObjectMapper().readTree(receivedBody.get());
            assertEquals("101", sent.path("emptyItems").path(0).path("workItemId").asString());
            // 반려가 아니어도 rejectionReason 필드는 null로 보내야 한다.
            assertTrue(sent.has("rejectionReason") && sent.get("rejectionReason").isNull());

            var fill = response.results().get(0);
            assertEquals("fill", fill.action());
            assertEquals(List.of("7010"), fill.sourceChunkIds());
            assertNull(fill.question());
            var ask = response.results().get(1);
            assertEquals("ask", ask.action());
            assertEquals("거래처 단가는 얼마인가요?", ask.question());
            assertNull(ask.content());

            var scope = runScopes.verify(receivedToken.get());
            assertNotNull(scope);
            assertTrue(scope.allows(RunScope.FIND_EVIDENCE, "17", "42", response.conversationId()));
        } finally {
            server.stop(0);
        }
    }
}
