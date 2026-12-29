package com.nagalge.domain.document.service;

import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScopes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

@Component
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupAiClient {
    private final RestClient client;
    private final String serviceToken;
    private final RunScopes runScopes;

    public FollowupAiClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.ai.followup-read-timeout:60s}") Duration readTimeout,
            RunScopes runScopes) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-005 호출에 사용할 서비스 토큰을 설정해야 합니다.");
        }
        this.serviceToken = serviceToken;
        this.runScopes = runScopes;
        var httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    /** 빈 필수 항목과 반려 정보를 IAPI-005에 보내고 항목별 채움 또는 질문을 받는다. */
    public FollowupResponse planFollowups(FollowupRequest request, String traceId) {
        Scope scope = request.scope();
        String runId = "run-followup-" + scope.handoverId() + "-" + traceId;
        // 작성 중인 건에는 승인본 ID가 없다.
        String runScope = runScopes.forEvidence(scope.companyId(), scope.handoverId(), "0", runId);
        var response = client.post()
                .uri("/internal/v1/followups")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(serviceToken))
                .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                .header("X-Trace-Id", traceId)
                .body(request)
                .retrieve()
                .toEntity(FollowupResponse.class);
        FollowupResponse followup = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || followup == null) {
            throw new IllegalStateException("IAPI-005에서 보완 질문 응답을 받지 못했습니다.");
        }
        return followup;
    }

    public record Scope(String companyId, String handoverId) {}

    /** 값이 비어 있는 필수 항목 */
    public record EmptyItem(String workItemId, String questionId, String name) {}

    /** 반려 때 이미 글이 있는 항목 */
    public record FilledItem(String workItemId, String questionId, String name, String content) {}

    /** rejectionReason은 반려가 아니면 null이고, 이때 filledItems는 비어 있어야 한다. */
    public record FollowupRequest(Scope scope, List<EmptyItem> emptyItems, String rejectionReason,
                                  List<FilledItem> filledItems) {}

    /** action이 fill이면 content와 sourceChunkIds, ask면 question만 있다. */
    public record FollowupResult(String workItemId, String action, String content,
                                 List<String> sourceChunkIds, String question) {}

    /** 근거가 충돌한 항목은 results에 없을 수 있다. */
    public record FollowupResponse(String conversationId, List<FollowupResult> results,
                                   List<JsonNode> aiCalls, List<JsonNode> toolCalls) {}
}
