package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.FollowupAiDto.PlanFollowups;
import com.nagalge.domain.document.dto.FollowupAiDto.PlannedFollowups;
import com.nagalge.domain.document.dto.FollowupAiDto.Scope;
import com.nagalge.global.security.InternalServiceTokenFilter;
import com.nagalge.global.security.RunScopes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/** AI 서버의 보완 질문 만들기 (IAPI-005) 호출. 재시도는 작업을 다시 실행하는 쪽에서 한다 */
@Component
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupAiClient {

    // 스케줄러가 실행권 유효 시간을 확인할 때도 쓴다
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final String FOLLOWUPS_URI = "/internal/v1/followups";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String RUN_ID_PREFIX = "run-followup-";
    private static final String NO_DOCUMENT = "0";      // 작성 중인 건에는 승인본 ID가 없다

    private final RunScopes runScopes;
    private final String serviceToken;
    private final RestClient restClient;

    public FollowupAiClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.ai.followup-read-timeout:60s}") Duration readTimeout,
            RunScopes runScopes
    ) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-005 호출에 사용할 서비스 토큰을 설정해야 합니다.");
        }

        this.runScopes = runScopes;
        this.serviceToken = serviceToken;

        // uvicorn은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1로 고정한다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);

        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    /** 빈 필수 항목과 반려 정보를 IAPI-005에 보내고 항목별 채움 또는 질문을 받는다 */
    public PlannedFollowups planFollowups(PlanFollowups request, String traceId) {
        Scope scope = request.scope();
        String runId = RUN_ID_PREFIX + scope.handoverId() + "-" + traceId;
        String runScope = runScopes.forEvidence(scope.companyId(), scope.handoverId(), NO_DOCUMENT, runId);

        ResponseEntity<PlannedFollowups> response = restClient.post()
                .uri(FOLLOWUPS_URI)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(serviceToken))
                .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                .header(TRACE_ID_HEADER, traceId)
                .body(request)
                .retrieve()
                .toEntity(PlannedFollowups.class);

        PlannedFollowups followup = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || followup == null) {
            throw new IllegalStateException("IAPI-005에서 보완 질문 응답을 받지 못했습니다.");
        }

        return followup;
    }
}
