package com.nagalge.domain.knowledge.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.SaveResult;
import com.nagalge.domain.material.exception.MaterialProcessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** JOB-02에서 IAPI-002를 호출해 임시 그래프에 저장할 추출 결과를 받는다. */
@Service
public class GraphExtractionService {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(120);

    private final GraphPersistenceService graphPersistenceService;
    private final RestClient restClient;

    public GraphExtractionService(GraphPersistenceService graphPersistenceService) {
        this.graphPersistenceService = graphPersistenceService;
        var http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(READ_TIMEOUT);
        restClient = RestClient.builder().requestFactory(factory).build();
    }

    public Outcome extractAndSaveDraft(
            URI aiServer, String serviceToken, String runScope, String traceId,
            GraphExtractionRequest request, MaterialSource material
    ) {
        var response = extract(aiServer, serviceToken, runScope, traceId, request);
        return new Outcome(graphPersistenceService.saveDraft(request, response, material), response.aiCalls());
    }

    GraphExtractionResponse extract(
            URI aiServer, String serviceToken, String runScope, String traceId, GraphExtractionRequest request
    ) {
        if (request.chunks().isEmpty() || request.questions().isEmpty()) {
            return new GraphExtractionResponse(List.of(), List.of());
        }

        URI endpoint = extractionEndpoint(aiServer);
        requireHeader(serviceToken, "service token");
        requireHeader(runScope, "X-Run-Scope");
        requireHeader(traceId, "X-Trace-Id");

        var httpResponse = restClient.post()
                .uri(endpoint)
                .headers(headers -> headers.setBearerAuth(serviceToken))
                .header("X-Run-Scope", runScope)
                .header("X-Trace-Id", traceId)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .toEntity(GraphExtractionResponse.class);

        if (httpResponse.getStatusCode() != HttpStatus.OK) {
            throw MaterialProcessException.invalidAiOutput();
        }
        var response = httpResponse.getBody();
        if (response == null || response.facts() == null || response.aiCalls() == null
                || response.aiCalls().stream().anyMatch(Objects::isNull)) {
            throw MaterialProcessException.invalidAiOutput();
        }
        return new GraphExtractionResponse(
                response.facts(), List.copyOf(response.aiCalls())
        );
    }

    private static URI extractionEndpoint(URI server) {
        var host = server.getHost();
        boolean local = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
        if (host == null || server.getUserInfo() != null
                || !("https".equalsIgnoreCase(server.getScheme())
                        || (local && "http".equalsIgnoreCase(server.getScheme())))) {
            throw new IllegalArgumentException("Graph extraction requires HTTPS outside local development");
        }
        return server.resolve("/internal/v1/graph-extractions");
    }

    private static void requireHeader(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    public record Outcome(
            SaveResult saved,
            List<Map<String, Object>> aiCalls
    ) { }
}
