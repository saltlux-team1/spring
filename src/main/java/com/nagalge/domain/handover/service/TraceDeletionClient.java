package com.nagalge.domain.handover.service;

import com.nagalge.domain.handover.dto.TraceDeletionDto.*;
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

/** 닫힌 건의 LangSmith 기록 삭제 (IAPI-011) 호출. 반복해서 불러도 남은 기록만 지운다 */
@Component
public class TraceDeletionClient {
    private static final String TRACE_DELETIONS_URI = "/internal/v1/trace-deletions";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private final RestClient restClient;
    private final String serviceToken;
    private final RunScopes runScopes;
    private final ObjectMapper objectMapper;

    public TraceDeletionClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.close.trace-read-timeout:60s}") Duration readTimeout,
            RunScopes runScopes,
            ObjectMapper objectMapper
    ) {
        this.serviceToken = serviceToken;
        this.runScopes = runScopes;
        this.objectMapper = objectMapper;

        // uvicorn은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1로 고정한다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    /** IAPI-011 기록 삭제. LangSmith가 삭제를 접수한 기록 수를 돌려준다 */
    public int delete(String companyId, String handoverId, String traceId) {
        // 토큰이 없어도 건 데이터 삭제는 계속해야 하므로 서버를 켤 때가 아니라 여기서 실패한다
        if (serviceToken.isBlank()) throw new TraceDeletionException("SERVICE_UNAUTHORIZED", false, null);

        DeletedTraces response = send(new Scope(companyId, handoverId), traceId);
        if (response == null || response.deletedCount() == null) {
            throw new TraceDeletionException("AI_OUTPUT_INVALID", true, null);
        }

        return response.deletedCount();
    }

    // 외부 호출 오류는 여기서 모두 TraceDeletionException으로 바꾼다
    private DeletedTraces send(Scope scope, String traceId) {
        try {
            String runScope = runScopes.forTraceDeletion(scope.companyId(), scope.handoverId(), traceId);

            return restClient.post()
                    .uri(TRACE_DELETIONS_URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                    .header(TRACE_ID_HEADER, traceId)
                    .body(new DeleteTraces(scope))
                    .retrieve()
                    .body(DeletedTraces.class);
        } catch (RestClientResponseException e) {
            throw toException(e);
        } catch (ResourceAccessException e) {
            String code = e.getCause() instanceof HttpTimeoutException ? "AI_TIMEOUT" : "AI_UNAVAILABLE";
            throw new TraceDeletionException(code, true, e);
        } catch (RestClientException e) {
            throw new TraceDeletionException("AI_OUTPUT_INVALID", true, e);
        }
    }

    // 오류 본문에 재시도 여부가 없으면 서버 오류(5xx)만 다시 시도한다
    private TraceDeletionException toException(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        String code = "HTTP_" + status;
        boolean retryable = status >= 500;

        try {
            JsonNode body = objectMapper.readTree(e.getResponseBodyAsByteArray());
            if (body != null && body.hasNonNull("businessCode")) code = body.get("businessCode").asString();
            if (body != null && body.hasNonNull("retryable")) retryable = body.get("retryable").asBoolean();
        } catch (JacksonException ignored) {
            // JSON이 아닌 오류 본문이면 HTTP 상태만으로 정한다
        }

        return new TraceDeletionException(code, retryable, e);
    }
}
