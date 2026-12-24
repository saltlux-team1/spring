package com.nagalge.domain.inquiry.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.inquiry.dto.BetaAnswerDto.*;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.Error;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.log.TraceIdFilter;
import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScopes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Set;

/* AI 서버의 베타봇 답 만들기 (IAPI-007) 호출. 재시도는 AI 서버가 하므로 여기서는 하지 않는다 */
@Component
public class BetaAnswerClient {
    private static final Logger log = LoggerFactory.getLogger(BetaAnswerClient.class);
    private static final Set<String> VERDICTS =
            Set.of(BetabotMessage.ANSWERED, BetabotMessage.UNKNOWN, BetabotMessage.OUT_OF_SCOPE);

    private final RestClient client;
    private final String serviceToken;
    private final RunScopes runScopes;

    public BetaAnswerClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.ai.timeout}") Duration timeout,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            RunScopes runScopes) {
        this.serviceToken = serviceToken;
        this.runScopes = runScopes;
        // uvicorn 은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1 로 고정한다
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build());
        factory.setReadTimeout(timeout);

        this.client = RestClient
                .builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    /* documentId: 답의 기준이 되는 승인본 */
    public Response answer(Request request, Long documentId) {

        if (serviceToken.isBlank()) {
            log.error("BACKEND_SERVICE_TOKEN 이 없어 AI 서버를 부를 수 없음");
            throw new BusinessException(AI_PROVIDER_UNCONFIGURED);
        }

        Scope scope = request.scope();
        String traceId = MDC.get(TraceIdFilter.TRACE_ID);
        // AI 서버가 만드는 conversationId 와 같은 형식이어야 한다 (ai: beta_answer_service.conversation_id_of).
        // 다르면 근거 찾기가 GRAPH_SCOPE_MISMATCH 로 막힌다
        String runId = "run-beta-" + scope.handoverId() + "-" + traceId;
        String runScope = runScopes.forApprovedEvidence(scope.companyId(), scope.handoverId(), documentId.toString(),
                runId);
        Response response;
        try {
            response = client.post()
                    .uri("/internal/v1/beta-answers")
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                    .header("X-Trace-Id", traceId)
                    .body(request)
                    .retrieve()
                    .body(Response.class);
        } catch (RestClientResponseException e) {
            throw new BusinessException(toErrorCode(e));
        } catch (RestClientException e) {
            log.warn("AI 서버 호출 실패: {}", e.getMessage());
            throw new BusinessException(toErrorCode(e));
        }

        if (response == null || response.verdict() == null || !VERDICTS.contains(response.verdict())
                || BetabotMessage.ANSWERED.equals(response.verdict())
                && (response.answer() == null || response.answer().isBlank())) {
            log.warn("AI 서버 응답이 완전하지 않음");
            throw new BusinessException(AI_ANSWER_INCOMPLETE);
        }

        return response;
    }

    /* AI 서버가 돌려준 오류를 화면 API 의 오류로 바꾼다 */
    private ErrorCode toErrorCode(RestClientResponseException e) {

        String code = null;
        try {
            Error error = e.getResponseBodyAs(Error.class);
            code = error == null ? null : error.businessCode();
        } catch (RuntimeException ignored) {
            // 본문이 약속한 형식이 아니면 아래에서 INTERNAL 로 처리한다
        }
        log.warn("AI 서버 오류: {} {}", e.getStatusCode().value(), code);

        return switch (code == null ? "" : code) {
            case "AI_UNAVAILABLE", "EVIDENCE_STORE_UNAVAILABLE" -> AI_UNAVAILABLE;
            case "AI_ANSWER_INCOMPLETE", "AI_OUTPUT_INVALID" -> AI_ANSWER_INCOMPLETE;
            case "AI_PROVIDER_LIMIT" -> AI_PROVIDER_LIMIT;
            case "AI_PROVIDER_UNCONFIGURED" -> AI_PROVIDER_UNCONFIGURED;
            case "AI_TIMEOUT" -> AI_TIMEOUT;
            case "HANDOVER_UNAVAILABLE" -> NOT_FOUND;   // 답하는 사이 건이 종료됨
            default -> INTERNAL;
        };
    }

    /* 답을 받지 못했거나 읽지 못함 */
    private ErrorCode toErrorCode(RestClientException e) {

        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) return AI_UNAVAILABLE;
            if (cause instanceof HttpTimeoutException) return AI_TIMEOUT;
        }

        return AI_ANSWER_INCOMPLETE;
    }
}
