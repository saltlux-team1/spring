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
            "SERVICE_UNAUTHORIZED", "RUN_SCOPE_INVALID", "GRAPH_SCOPE_MISMATCH", "AI_PROVIDER_UNCONFIGURED",
            "HANDOVER_UNAVAILABLE");

    private static final String RUN_SCOPE_HEADER = "X-Run-Scope";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String AI_OUTPUT_INVALID = "AI_OUTPUT_INVALID";

    private final RestClient restClient;
    private final String serviceToken;
    private final ObjectMapper objectMapper;

    public AiServerHttp(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.ai.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${nagalge.ai.read-timeout-ms:60000}") int readTimeoutMs,
            ObjectMapper objectMapper
    ) {
        // uvicorn 은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1 로 고정한다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
        this.serviceToken = serviceToken;
        this.objectMapper = objectMapper;
    }

    /**
     * 실패하면 EvalAiException. 받은 본문이 비어 있어도 실패로 본다.
     * 서버를 끄느라 중단되면 IllegalStateException을 던진다. 문항 오류로 저장하지 않고 다음 작업자가 이어 가게 한다
     */
    public <T> T post(String path, Call call, Object body, Class<T> type) {
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new EvalAiException(
                    "SERVICE_UNAUTHORIZED", true, false, "nagalge.internal.backend-service-token 없음");
        }

        T result;
        try {
            result = send(path, call, body, type);
        } catch (ResourceAccessException e) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException(path + " 호출 중단", e);
            String code = isTimeout(e) ? "AI_TIMEOUT" : "AI_UNAVAILABLE";
            throw new EvalAiException(code, false, true, path + " " + e.getMessage());
        } catch (RestClientException e) {
            // 성공 응답이지만 본문을 읽지 못함
            throw new EvalAiException(AI_OUTPUT_INVALID, false, true, path + " " + e.getMessage());
        }
        if (result == null) throw new EvalAiException(AI_OUTPUT_INVALID, false, true, path + " 빈 응답");

        return result;
    }

    private <T> T send(String path, Call call, Object body, Class<T> type) {
        return restClient.post()
                .uri(path)
                .headers(headers -> {
                    headers.setBearerAuth(serviceToken);
                    headers.set(RUN_SCOPE_HEADER, call.runScope());
                    headers.set(TRACE_ID_HEADER, call.traceId());
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, (request, response) -> {
                    throw toException(response);
                })
                .body(type);
    }

    private static boolean isTimeout(ResourceAccessException e) {
        return e.getCause() instanceof HttpTimeoutException || e.getCause() instanceof SocketTimeoutException;
    }

    private EvalAiException toException(ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        String code = null;
        Boolean retryable = null;
        try {
            JsonNode body = objectMapper.readTree(response.getBody().readAllBytes());
            if (body != null && body.hasNonNull("businessCode")) code = body.get("businessCode").asString();
            if (body != null && body.hasNonNull("retryable")) retryable = body.get("retryable").asBoolean();
        } catch (RuntimeException ignored) {
            // JSON 이 아닌 오류 본문이면 HTTP 상태만으로 정한다
        }

        if (code == null) code = status == 404 ? "NOT_FOUND" : "INTERNAL";
        // 주소가 없으면 AI 서버에 아직 배포되지 않은 API 다
        boolean fatal = FATAL.contains(code) || status == 404;
        if (retryable == null) retryable = status >= 500;

        return new EvalAiException(code, fatal, retryable, "HTTP " + status);
    }
}
