package com.nagalge.domain.handover.service;

import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScopes;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.*;
import java.time.Duration;

// IAPI-011 닫힌 건의 LangSmith 기록 삭제. 반복해서 불러도 남은 기록만 지운다
@Component
public class TraceDeletionClient {
    private final RestClient client;
    private final String serviceToken;
    private final RunScopes runScopes;
    private final ObjectMapper json;

    private record Scope(String companyId, String handoverId) {}

    private record Request(Scope scope) {}

    private record Response(Integer deletedCount) {}

    public TraceDeletionClient(@Value("${nagalge.ai.base-url}") String baseUrl,
                               @Value("${nagalge.internal.backend-service-token}") String serviceToken,
                               @Value("${nagalge.close.trace-read-timeout:60s}") Duration readTimeout,
                               RunScopes runScopes, ObjectMapper json) {
        this.serviceToken = serviceToken;
        this.runScopes = runScopes;
        this.json = json;
        var http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    // LangSmith가 삭제를 접수한 기록 수를 돌려준다
    public int delete(String companyId, String handoverId, String traceId) {
        // 토큰이 없어도 건 데이터 삭제는 계속해야 하므로 서버를 켤 때가 아니라 여기서 실패한다
        if (serviceToken.isBlank()) throw new TraceDeletionException("SERVICE_UNAUTHORIZED", false, null);
        try {
            Response body = client.post()
                    .uri("/internal/v1/trace-deletions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(h -> h.setBearerAuth(serviceToken))
                    .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER,
                            runScopes.forTraceDeletion(companyId, handoverId, traceId))
                    .header("X-Trace-Id", traceId)
                    .body(new Request(new Scope(companyId, handoverId)))
                    .retrieve()
                    .body(Response.class);
            if (body == null || body.deletedCount() == null)
                throw new TraceDeletionException("AI_OUTPUT_INVALID", true, null);
            return body.deletedCount();
        } catch (RestClientResponseException e) {
            throw rejected(e);
        } catch (ResourceAccessException e) {
            throw new TraceDeletionException(
                    e.getCause() instanceof HttpTimeoutException ? "AI_TIMEOUT" : "AI_UNAVAILABLE", true, e);
        } catch (RestClientException e) {
            throw new TraceDeletionException("AI_OUTPUT_INVALID", true, e);
        }
    }

    // 오류 본문에 재시도 여부가 없으면 서버 오류(5xx)만 다시 시도한다
    private TraceDeletionException rejected(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        String code = "HTTP_" + status;
        boolean retryable = status >= 500;
        try {
            JsonNode body = json.readTree(e.getResponseBodyAsByteArray());
            if (body != null && body.hasNonNull("businessCode")) code = body.get("businessCode").asString();
            if (body != null && body.hasNonNull("retryable")) retryable = body.get("retryable").asBoolean();
        } catch (JacksonException ignored) {
            // JSON이 아닌 오류 본문
        }
        return new TraceDeletionException(code, retryable, e);
    }
}
