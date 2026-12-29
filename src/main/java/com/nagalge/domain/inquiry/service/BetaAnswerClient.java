package com.nagalge.domain.inquiry.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.inquiry.dto.BetaAnswerDto.*;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.log.TraceIdFilter;
import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScopes;
import lombok.extern.slf4j.Slf4j;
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

/** AI 서버의 베타봇 답 만들기 (IAPI-007) 호출. 재시도는 AI 서버가 하므로 여기서는 하지 않는다 */
@Slf4j
@Component
public class BetaAnswerClient {
    private static final String BETA_ANSWERS_URI = "/internal/v1/beta-answers";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String RUN_ID_PREFIX = "run-beta-";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Set<String> VERDICTS =
            Set.of(BetabotMessage.ANSWERED, BetabotMessage.UNKNOWN, BetabotMessage.OUT_OF_SCOPE);

    private final RunScopes runScopes;
    private final String serviceToken;
    private final RestClient restClient;

    public BetaAnswerClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.ai.timeout}") Duration timeout,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            RunScopes runScopes
    ) {
        this.runScopes = runScopes;
        this.serviceToken = serviceToken;

        // uvicorn 은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1 로 고정한다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);

        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    /** IAPI-007 베타봇 답 만들기. documentId 는 답의 기준이 되는 승인본이다 */
    public CreatedAnswer createAnswer(CreateAnswer request, Long documentId) {

        if (serviceToken.isBlank()) {
            log.error("BACKEND_SERVICE_TOKEN 이 없어 AI 서버를 부를 수 없음");
            throw new BusinessException(AI_PROVIDER_UNCONFIGURED);
        }

        CreatedAnswer response = send(request, documentId);
        checkComplete(response);

        return response;
    }

    /* 요청을 보내고 응답을 받는다. 외부 호출 오류는 여기서 모두 BusinessException 으로 바꾼다 */
    private CreatedAnswer send(CreateAnswer request, Long documentId) {
        String traceId = MDC.get(TraceIdFilter.TRACE_ID);
        String runScope = issueRunScope(request.scope(), documentId, traceId);

        try {
            return restClient.post()
                    .uri(BETA_ANSWERS_URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                    .header(TRACE_ID_HEADER, traceId)
                    .body(request)
                    .retrieve()
                    .body(CreatedAnswer.class);
        } catch (RestClientResponseException e) {
            throw new BusinessException(toResponseErrorCode(e));
        } catch (RestClientException e) {
            log.warn("AI 서버 호출 실패: {}", e.getMessage());
            throw new BusinessException(toConnectionErrorCode(e));
        }
    }

    /* 이번 질문에서 이 승인본의 근거만 찾을 수 있는 토큰. AI 서버가 근거 찾기를 부를 때 그대로 돌려보낸다 */
    private String issueRunScope(Scope scope, Long documentId, String traceId) {
        // AI 서버가 만드는 conversationId 와 같은 형식이어야 한다 (ai: beta_answer_service.conversation_id_of).
        // 다르면 근거 찾기가 GRAPH_SCOPE_MISMATCH 로 막힌다
        String runId = RUN_ID_PREFIX + scope.handoverId() + "-" + traceId;

        return runScopes.forApprovedEvidence(scope.companyId(), scope.handoverId(), documentId.toString(), runId);
    }

    /* 약속한 판정이 아니거나, 답했다면서 답이 비어 있으면 끊긴 응답으로 본다 */
    private void checkComplete(CreatedAnswer response) {
        boolean known = response != null && response.verdict() != null && VERDICTS.contains(response.verdict());
        boolean complete = known && (!BetabotMessage.ANSWERED.equals(response.verdict()) || hasAnswer(response));

        if (!complete) {
            log.warn("AI 서버 응답이 완전하지 않음");
            throw new BusinessException(AI_ANSWER_INCOMPLETE);
        }
    }

    private boolean hasAnswer(CreatedAnswer response) {

        return response.answer() != null && !response.answer().isBlank();
    }

    /* AI 서버가 돌려준 오류를 화면 API 의 오류로 바꾼다 */
    private ErrorCode toResponseErrorCode(RestClientResponseException e) {
        String businessCode = findBusinessCode(e);
        log.warn("AI 서버 오류: {} {}", e.getStatusCode().value(), businessCode);

        return switch (businessCode) {
            case "AI_UNAVAILABLE", "EVIDENCE_STORE_UNAVAILABLE" -> AI_UNAVAILABLE;
            case "AI_ANSWER_INCOMPLETE", "AI_OUTPUT_INVALID" -> AI_ANSWER_INCOMPLETE;
            case "AI_PROVIDER_LIMIT" -> AI_PROVIDER_LIMIT;
            case "AI_PROVIDER_UNCONFIGURED" -> AI_PROVIDER_UNCONFIGURED;
            case "AI_TIMEOUT" -> AI_TIMEOUT;
            case "HANDOVER_UNAVAILABLE" -> NOT_FOUND;   // 답하는 사이 건이 종료됨
            case null, default -> INTERNAL;
        };
    }

    /* 본문이 약속한 형식이 아니면 null */
    private String findBusinessCode(RestClientResponseException e) {
        try {
            Failure failure = e.getResponseBodyAs(Failure.class);

            return failure == null ? null : failure.businessCode();
        } catch (RuntimeException parseError) {
            log.warn("AI 서버 오류 본문을 읽지 못함: {}", parseError.getClass().getSimpleName());

            return null;
        }
    }

    /* 답을 받지 못했거나 읽지 못함 */
    private ErrorCode toConnectionErrorCode(RestClientException e) {

        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            // HttpConnectTimeoutException 은 HttpTimeoutException 의 하위라 먼저 확인한다
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
                return AI_UNAVAILABLE;
            }
            if (cause instanceof HttpTimeoutException) return AI_TIMEOUT;
        }

        return AI_ANSWER_INCOMPLETE;
    }
}
