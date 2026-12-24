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
import java.time.LocalDate;
import java.util.List;

@Component
@ConditionalOnProperty(name = "nagalge.ai.draft-enabled", havingValue = "true")
public class DraftAiClient {
    private final RestClient client;
    private final String serviceToken;
    private final RunScopes runScopes;

    public DraftAiClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.ai.draft-read-timeout:60s}") Duration readTimeout,
            RunScopes runScopes) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-004 호출에 사용할 서비스 토큰을 설정해야 합니다.");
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

    /** 준비된 문항과 확정 값을 IAPI-004에 보내고 문항별 초안 응답을 받는다. */
    public DraftResponse writeDraft(DraftRequest request, String traceId) {
        Scope scope = request.scope();
        String runId = "run-draft-" + scope.handoverId() + "-" + traceId;
        // 초안 작성 시점에는 승인본 ID가 없다.
        String runScope = runScopes.forEvidence(scope.companyId(), scope.handoverId(), "0", runId);
        var response = client.post()
                .uri("/internal/v1/drafts")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(serviceToken))
                .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                .header("X-Trace-Id", traceId)
                .body(request)
                .retrieve()
                .toEntity(DraftResponse.class);
        DraftResponse draft = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || draft == null) {
            throw new IllegalStateException("IAPI-004에서 초안 응답을 받지 못했습니다.");
        }
        return draft;
    }

    public record Scope(String companyId, String handoverId) {}

    public record Question(String questionId, String section, String name, boolean required) {}

    public record ConfirmedValue(String questionId, String value, LocalDate decidedOn, List<String> sourceChunkIds) {}

    public record DraftRequest(Scope scope, List<Question> questions, List<ConfirmedValue> confirmedValues) {}

    public record DraftAnswer(String questionId, String content, List<String> sourceChunkIds) {}

    public record DraftResponse(String conversationId, List<DraftAnswer> answers,
                                List<JsonNode> aiCalls, List<JsonNode> toolCalls) {}
}
