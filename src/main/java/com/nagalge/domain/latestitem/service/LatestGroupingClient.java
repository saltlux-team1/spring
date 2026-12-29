package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.latestitem.dto.LatestGroupingDto.GroupValues;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.GroupedValues;
import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.global.security.InternalServiceTokenFilter;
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

/** IAPI-003 최신본 그룹 나누기 */
@Component
@ConditionalOnProperty(name = "nagalge.latest.enabled")
public class LatestGroupingClient {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final String LATEST_GROUPINGS_URI = "/internal/v1/latest-groupings";
    private static final String TRACE_ID_HEADER = "X-Trace-Id";

    private final RestClient restClient;
    private final String serviceToken;
    private final String runScope;
    private final ObjectMapper objectMapper;

    public LatestGroupingClient(
            @Value("${nagalge.ai.base-url}") String baseUrl,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken,
            // 실행 범위의 서명 방식은 아직 정하지 않았다. 지금 AI 서버는 값이 있는지만 본다
            @Value("${nagalge.ai.latest-run-scope:latest_pick}") String runScope,
            @Value("${nagalge.latest.read-timeout:120s}") Duration readTimeout,
            ObjectMapper objectMapper
    ) {
        if (serviceToken.isBlank()) {
            throw new IllegalArgumentException("IAPI-003 호출에 사용할 BACKEND_SERVICE_TOKEN을 설정해야 합니다.");
        }
        this.serviceToken = serviceToken;
        this.runScope = runScope;
        this.objectMapper = objectMapper;

        // uvicorn은 HTTP/2 전환 요청을 처리하지 못해 HTTP/1.1로 고정한다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    public GroupedValues group(GroupValues request, String traceId) {
        try {
            GroupedValues response = restClient.post()
                    .uri(LATEST_GROUPINGS_URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> headers.setBearerAuth(serviceToken))
                    .header(InternalServiceTokenFilter.RUN_SCOPE_HEADER, runScope)
                    .header(TRACE_ID_HEADER, traceId)
                    .body(request)
                    .retrieve()
                    .body(GroupedValues.class);
            if (response == null || response.groups() == null || response.aiCalls() == null) {
                throw MaterialProcessException.invalidAiOutput();
            }

            return response;
        } catch (RestClientResponseException e) {
            throw MaterialProcessException.aiRejected(e, objectMapper);
        } catch (ResourceAccessException e) {
            throw MaterialProcessException.aiConnectionFailed(e);
        } catch (RestClientException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
    }
}
