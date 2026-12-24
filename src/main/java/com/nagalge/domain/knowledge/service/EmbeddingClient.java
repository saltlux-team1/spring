package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.repository.ChunkRepository.AiCall;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;

// IAPI-001 임베딩. 가린 글만 보낸다
@Component
@ConditionalOnProperty(name = "nagalge.ai.base-url")
public class EmbeddingClient {
    private final RestClient client;
    private final String serviceToken;
    private final String runScope;
    private final ObjectMapper json;

    public record Input(String ref, String text) {}

    public record Vector(String ref, float[] vector) {}

    public record Response(String model, int dimension, List<Vector> vectors, List<AiCall> aiCalls) {}

    private record Scope(String companyId, String handoverId) {}

    private record Request(Scope scope, String purpose, List<Input> inputs) {}

    public EmbeddingClient(@Value("${nagalge.ai.base-url}") String baseUrl,
                           @Value("${nagalge.ai.backend-service-token:${BACKEND_SERVICE_TOKEN:}}") String serviceToken,
                           // 실행 범위의 서명 방식은 아직 정하지 않았다. 지금 AI 서버는 값이 있는지만 본다
                           @Value("${nagalge.ai.material-run-scope:material_process}") String runScope,
                           @Value("${nagalge.ai.embedding-read-timeout:60s}") Duration readTimeout,
                           ObjectMapper json) {
        if (serviceToken.isBlank())
            throw new IllegalArgumentException("IAPI-001 호출에 사용할 BACKEND_SERVICE_TOKEN을 설정해야 합니다.");
        this.serviceToken = serviceToken;
        this.runScope = runScope;
        this.json = json;
        var http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    Response embed(long companyId, long handoverId, List<Input> inputs, String traceId) {
        var request = new Request(new Scope(Long.toString(companyId), Long.toString(handoverId)),
                "material_index", inputs);
        try {
            Response body = client.post()
                    .uri("/internal/v1/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(h -> h.setBearerAuth(serviceToken))
                    .header("X-Run-Scope", runScope)
                    .header("X-Trace-Id", traceId)
                    .body(request)
                    .retrieve()
                    .body(Response.class);
            if (body == null || body.vectors() == null || body.aiCalls() == null) throw invalidOutput();
            return body;
        } catch (RestClientResponseException e) {
            throw failure(e);
        } catch (ResourceAccessException e) {
            boolean timeout = e.getCause() instanceof HttpTimeoutException;
            throw new MaterialProcessException(timeout ? "AI_TIMEOUT" : "AI_UNAVAILABLE", true);
        } catch (RestClientException e) {
            throw invalidOutput();
        }
    }

    static MaterialProcessException invalidOutput() {
        return new MaterialProcessException("AI_OUTPUT_INVALID", true);
    }

    // 서버 간 오류는 다시 시도해도 되는지(retryable)를 함께 알려 준다
    private MaterialProcessException failure(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        boolean retryable = status == 408 || status == 429 || status >= 500;
        String code = "AI_UNAVAILABLE";
        try {
            JsonNode body = json.readTree(e.getResponseBodyAsByteArray());
            String given = body.path("businessCode").asString("");
            if (given.matches("[A-Z_]{1,50}")) code = given;
            retryable = body.path("retryable").asBoolean(retryable);
        } catch (JacksonException ignored) {
            // 응답이 JSON이 아니면 상태 코드로 판단한다
        }
        return new MaterialProcessException(code, retryable);
    }
}
