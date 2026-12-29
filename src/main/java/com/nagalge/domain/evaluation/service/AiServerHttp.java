package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.Call;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Set;

/**
 * Spring → AI 서버 내부 API 호출 (/internal/v1/*).
 * Authorization: Bearer {backendServiceToken}, X-Run-Scope, X-Trace-Id 를 붙이고,
 * 실패하면 AI 서버 오류 본문의 businessCode·retryable 로 {@link EvalAiException} 을 만든다.
 */
@Component
public class AiServerHttp {
    // 문항을 바꿔도 같은 결과가 나는 오류 → 실행 전체 실패
    private static final Set<String> FATAL = Set.of(
            "SERVICE_UNAUTHORIZED", "RUN_SCOPE_INVALID", "GRAPH_SCOPE_MISMATCH", "AI_PROVIDER_UNCONFIGURED");

    private final RestClient client;
    private final String token;
    private final ObjectMapper json;

    public AiServerHttp(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String token,
            @Value("${nagalge.ai.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${nagalge.ai.read-timeout-ms:60000}") int readTimeoutMs,
            ObjectMapper json) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.token = token;
        this.json = json;
    }

    public <T> T post(String path, Call call, Object body, Class<T> type) {
        if (token == null || token.isBlank()) {
            throw new EvalAiException("SERVICE_UNAUTHORIZED", true, false, "nagalge.internal.backend-service-token 없음");
        }
        T result;
        try {
            result = client.post()
                    .uri(path)
                    .headers(h -> {
                        h.setBearerAuth(token);
                        h.set("X-Run-Scope", call.runScope());
                        h.set("X-Trace-Id", call.traceId());
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        throw error(res);
                    })
                    .body(type);
        } catch (ResourceAccessException e) {
            boolean timeout = e.getCause() instanceof HttpTimeoutException
                    || e.getCause() instanceof SocketTimeoutException;
            throw new EvalAiException(timeout ? "AI_TIMEOUT" : "AI_UNAVAILABLE", false, true,
                    path + " " + e.getMessage());
        } catch (EvalAiException e) {
            throw e;
        } catch (RestClientException e) {
            // 성공 응답이지만 본문을 읽지 못함
            throw new EvalAiException("AI_OUTPUT_INVALID", false, true, path + " " + e.getMessage());
        }
        if (result == null) throw new EvalAiException("AI_OUTPUT_INVALID", false, true, path + " 빈 응답");
        return result;
    }

    private EvalAiException error(ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        String code = null;
        Boolean retryable = null;
        try {
            JsonNode body = json.readTree(res.getBody().readAllBytes());
            if (body != null && body.hasNonNull("businessCode")) code = body.get("businessCode").asString();
            if (body != null && body.hasNonNull("retryable")) retryable = body.get("retryable").asBoolean();
        } catch (RuntimeException ignored) {
            // JSON 이 아닌 오류 본문
        }
        if (code == null) code = status == 404 ? "NOT_FOUND" : "INTERNAL";
        // 주소가 없으면 AI 서버에 아직 배포되지 않은 API 다
        boolean fatal = FATAL.contains(code) || status == 404;
        return new EvalAiException(code, fatal, retryable != null ? retryable : status >= 500,
                "HTTP " + status);
    }
}
