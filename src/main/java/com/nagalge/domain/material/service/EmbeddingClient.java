package com.nagalge.domain.material.service;

import com.nagalge.domain.inquiry.dto.BetaAnswerDto.AiCall;
import com.nagalge.domain.material.exception.MaterialProcessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

/** IAPI-001 임베딩. 가린 글만 보낸다 */
@Component
@ConditionalOnProperty(name = "nagalge.material.enabled")
public class EmbeddingClient {
    private final RestClient restClient;
    private final String serviceToken;
    private final String runScope;
    private final ObjectMapper objectMapper;

    public record Input(String ref, String text) {}

    public record Vector(String ref, float[] vector) {}

    public record Response(
            String model,
            int dimension,
            List<Vector> vectors,
            List<AiCall> aiCalls
    ) {}

    private record Scope(String companyId, String handoverId) {}

    private record Request(
            Scope scope,
            String purpose,
            List<Input> inputs
    ) {}

    public EmbeddingClient(@Value("${nagalge.ai.base-url}") String baseUrl,
                           @Value("${nagalge.internal.backend-service-token}") String serviceToken,
                           // 실행 범위의 서명 방식은 아직 정하지 않았다. 지금 AI 서버는 값이 있는지만 본다
                           @Value("${nagalge.ai.material-run-scope:material_process}") String runScope,
                           @Value("${nagalge.ai.embedding-read-timeout:60s}") Duration readTimeout,
                           ObjectMapper objectMapper) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-001 호출에 사용할 BACKEND_SERVICE_TOKEN을 설정해야 합니다.");
        }
        this.serviceToken = serviceToken;
        this.runScope = runScope;
        this.objectMapper = objectMapper;
        var http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    Response embed(long companyId, long handoverId, List<Input> inputs, String traceId) {
        var request = new Request(new Scope(Long.toString(companyId), Long.toString(handoverId)),
                "material_index", inputs);
        try {
            Response body = restClient.post()
                    .uri("/internal/v1/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header("X-Run-Scope", runScope)
                    .header("X-Trace-Id", traceId)
                    .body(request)
                    .retrieve()
                    .body(Response.class);
            if (body == null || body.vectors() == null || body.aiCalls() == null) {
                throw MaterialProcessException.invalidAiOutput();
            }

            return body;
        } catch (RestClientResponseException e) {
            throw MaterialProcessException.aiRejected(e, objectMapper);
        } catch (ResourceAccessException e) {
            throw MaterialProcessException.aiConnectionFailed(e);
        } catch (RestClientException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
    }
}
