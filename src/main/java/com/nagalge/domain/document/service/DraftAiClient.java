package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.DraftAiDto.WriteDraft;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.dto.DraftAiDto.Scope;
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

/** AI 서버의 초안 쓰기 (IAPI-004) 호출. 재시도는 작업을 다시 실행하는 쪽에서 한다 */
@Component
@ConditionalOnProperty(name = "nagalge.ai.draft-enabled", havingValue = "true")
public class DraftAiClient {

    // 스케줄러가 실행권 유효 시간을 확인할 때도 쓴다
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final String DRAFTS_URI = "/internal/v1/drafts";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String RUN_ID_PREFIX = "run-draft-";
    private static final String NO_DOCUMENT = "0";      // 초안 작성 시점에는 승인본 ID가 없다

    private final RunScopes runScopes;
    private final String serviceToken;
    private final RestClient restClient;

    public DraftAiClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            @Value("${nagalge.ai.draft-read-timeout:60s}") Duration readTimeout,
            RunScopes runScopes
    ) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-004 호출에 사용할 서비스 토큰을 설정해야 합니다.");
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

    /** 준비된 문항과 확정 값을 IAPI-004에 보내고 문항별 초안 응답을 받는다 */
    public WrittenDraft writeDraft(WriteDraft request, String traceId) {
        Scope scope = request.scope();
        String runId = RUN_ID_PREFIX + scope.handoverId() + "-" + traceId;
        String runScope = runScopes.forEvidence(scope.companyId(), scope.handoverId(), NO_DOCUMENT, runId);

        ResponseEntity<WrittenDraft> response = restClient.post()
                .uri(DRAFTS_URI)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(serviceToken))
                .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                .header(TRACE_ID_HEADER, traceId)
                .body(request)
                .retrieve()
                .toEntity(WrittenDraft.class);

        WrittenDraft draft = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || draft == null) {
            throw new IllegalStateException("IAPI-004에서 초안 응답을 받지 못했습니다.");
        }

        return draft;
    }
}
