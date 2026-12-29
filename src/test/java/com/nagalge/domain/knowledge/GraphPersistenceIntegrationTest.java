package com.nagalge.domain.knowledge;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.GraphExtractionService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.RejectedFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Rejection;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.global.security.RunScopes;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
class GraphPersistenceIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MaterialSource MATERIAL = new MaterialSource("단가표.xlsx", LocalDate.of(2026, 11, 3));
    private static Driver driver;
    private static GraphPersistenceService graph;

    private String companyId;
    private String otherCompanyId;
    private GraphExtractionRequest request;
    private byte[] fixture;
    private GraphExtractionResponse response;

    @BeforeAll
    static void connect() throws IOException {
        driver = GraphDatabase.driver(System.getenv("NEO4J_TEST_URI"), AuthTokens.basic(
                Objects.requireNonNull(System.getenv("NEO4J_TEST_USERNAME")),
                Objects.requireNonNull(System.getenv("NEO4J_TEST_PASSWORD"))
        ));
        for (String statement : Files.readString(Path.of("neo4j", "constraints.cypher")).split(";")) {
            if (!statement.isBlank()) {
                driver.executableQuery(statement.strip()).execute();
            }
        }
        graph = new GraphPersistenceService(driver, JSON);
    }

    @AfterAll
    static void disconnect() {
        if (driver != null) {
            driver.close();
        }
    }

    @BeforeEach
    void prepare() throws IOException {
        long id = ThreadLocalRandom.current().nextLong(1_000_000_000L, Long.MAX_VALUE - 1);
        companyId = Long.toString(id);
        otherCompanyId = Long.toString(id + 1);
        request = request(new Scope(companyId, "501"));
        try (var resource = new ClassPathResource("neo4j-smoke/graph-extraction-response.json").getInputStream()) {
            fixture = resource.readAllBytes();
        }
        response = JSON.readValue(fixture, GraphExtractionResponse.class);
    }

    @AfterEach
    void clearTestGraph() {
        driver.executableQuery("""
                MATCH (node)
                WHERE (node:DraftFact OR node:Chunk)
                  AND node.companyId IN $companies AND node.handoverId IN ['501', '502']
                DETACH DELETE node
                """).withParameters(Map.of("companies", List.of(companyId, otherCompanyId))).execute();
    }

    @Test
    void loadsBothAnswersAndTheirThreeCitationsFromJson() {
        var saved = graph.saveDraft(request, response, MATERIAL);
        assertEquals(2, saved.savedFactCount());
        assertTrue(saved.rejectedFacts().isEmpty());

        var facts = graph.findDraft(request.scope());
        assertEquals(List.of("801", "802"), facts.stream().map(GraphPersistenceService.DraftFact::questionId).toList());
        assertEquals("1,200원", facts.getFirst().value());
        assertEquals("매월 말일", facts.getLast().value());
        assertEquals("2026-11-03", facts.getLast().decidedOn());
        assertEquals(Map.of("counterparty", "한빛상사"), facts.getFirst().metadata());
        assertEquals(List.of(
                new Source("7002", "단가표.xlsx", "2행", "2026-11-03", "material"),
                new Source("7003", "단가표.xlsx", "5행", "2026-11-03", "material")
        ), facts.getFirst().sources());
        assertEquals(List.of("7003"), facts.getLast().sources().stream().map(Source::chunkId).toList());
        assertEquals(List.of(2, 2, 3), counts(request.scope()));
    }

    @Test
    void rejectsUnknownSourcesQuestionsAndInvalidDatesWithoutLosingValidAnswers() {
        var mixed = new GraphExtractionResponse(List.of(
                response.facts().getFirst(),
                new Fact("802", "정산 주기", "매월 말일", null, Map.of(), List.of("7003", "9999")),
                new Fact("999", "양식에 없는 항목", "값", null, Map.of(), List.of("7003")),
                new Fact("802", "정산 주기", "매월 말일", "2026-02-30", Map.of(), List.of("7003"))
        ), List.of());

        var saved = graph.saveDraft(request, mixed, MATERIAL);
        assertEquals(1, saved.savedFactCount());
        assertEquals(List.of(
                new RejectedFact("802", Rejection.INVALID_SOURCE),
                new RejectedFact("999", Rejection.UNKNOWN_QUESTION),
                new RejectedFact("802", Rejection.INVALID_DATE)
        ), saved.rejectedFacts());
        assertEquals(List.of("801"), graph.findDraft(request.scope()).stream()
                .map(GraphPersistenceService.DraftFact::questionId).toList());
        assertEquals(List.of(1, 2, 2), counts(request.scope()));
    }

    @Test
    void concurrentAndRepeatedSavesDoNotDuplicateNodesOrLinks() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> graph.saveDraft(request, response, MATERIAL));
            var second = executor.submit(() -> graph.saveDraft(request, response, MATERIAL));
            assertEquals(2, first.get(20, TimeUnit.SECONDS).savedFactCount());
            assertEquals(2, second.get(20, TimeUnit.SECONDS).savedFactCount());
        }
        var firstFact = response.facts().getFirst();
        var reordered = new Fact(firstFact.questionId(), firstFact.item(), firstFact.value(),
                firstFact.decidedOn(), firstFact.metadata(), List.of("7003", "7002", "7003"));
        graph.saveDraft(request, new GraphExtractionResponse(List.of(reordered, response.facts().getLast()), List.of()),
                MATERIAL);
        assertEquals(List.of(2, 2, 3), counts(request.scope()));
    }

    @Test
    void keepsCompaniesAndHandoversSeparateAndRequiresBothIds() {
        var sameCompany = request(new Scope(companyId, "502"));
        var differentCompany = request(new Scope(otherCompanyId, "501"));
        graph.saveDraft(request, response, MATERIAL);
        graph.saveDraft(sameCompany, response, MATERIAL);
        graph.saveDraft(differentCompany, response, new MaterialSource("다른 회사.xlsx", null));

        assertEquals(List.of(2, 2, 3), counts(request.scope()));
        assertEquals(List.of(2, 2, 3), counts(sameCompany.scope()));
        assertEquals(List.of(2, 2, 3), counts(differentCompany.scope()));
        assertEquals("단가표.xlsx", graph.findDraft(request.scope()).getFirst().sources().getFirst().fileName());
        assertEquals("다른 회사.xlsx", graph.findDraft(differentCompany.scope()).getFirst().sources().getFirst().fileName());
        assertThrows(IllegalArgumentException.class, () -> new Scope(null, "501"));
        assertThrows(IllegalArgumentException.class, () -> new Scope(companyId, ""));
    }

    @Test
    void sendsIapi002RequestToFakeAiAndPersistsItsResponse() throws IOException {
        var received = new AtomicReference<List<String>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/graph-extractions", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                received.set(List.of(
                        exchange.getRequestMethod(),
                        headers.getFirst("Authorization"),
                        headers.getFirst("X-Run-Scope"),
                        headers.getFirst("X-Trace-Id"),
                        new String(exchange.getRequestBody().readAllBytes(), UTF_8)
                ));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, fixture.length);
                exchange.getResponseBody().write(fixture);
            }
        });

        server.start();
        try {
            var extraction = new GraphExtractionService(graph);
            var outcome = extraction.extractAndSaveDraft(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "test-service-token", "test-run-scope", "test-trace", request, MATERIAL);
            assertEquals(2, outcome.saved().savedFactCount());
            assertEquals("graph_extract", outcome.aiCalls().getFirst().get("purpose"));

            var http = received.get();
            assertEquals(List.of("POST", "Bearer test-service-token", "test-run-scope", "test-trace"), http.subList(0, 4));
            var body = JSON.readTree(http.getLast());
            assertEquals(companyId, body.path("scope").path("companyId").asString());
            assertEquals("501", body.path("scope").path("handoverId").asString());
            assertEquals("3001", body.path("materialId").asString());
            assertEquals("7003", body.path("chunks").get(1).path("chunkId").asString());
            assertEquals("801", body.path("questions").get(0).path("questionId").asString());
            assertEquals(List.of(2, 2, 3), counts(request.scope()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "GRAPH_EXTRACTION_TEST_URL", matches = ".+")
    void extractsFixtureThroughFastApiAndReadsTheDraftFromNeo4j() {
        var fixtureRequest = new GraphExtractionRequest(request.scope(), request.materialId(),
                List.of(new Chunk("7002", "주요 거래처 단가: 1,200원", "2행"),
                        new Chunk("7003", "주요 거래처 단가: 1,200원\n정산 주기: 매월 말일", "5행")),
                List.of(new Question("801", "거래처", "주요 거래처 단가", true),
                        new Question("802", "정산", "정산 주기", true),
                        new Question("803", null, "담당자", true)));
        var uri = URI.create(System.getenv("GRAPH_EXTRACTION_TEST_URL"));
        var token = Objects.requireNonNull(System.getenv("BACKEND_SERVICE_TOKEN"));
        var scopes = new RunScopes("evidence-test-key",
                Objects.requireNonNull(System.getenv("GRAPH_EXTRACTION_SCOPE_SECRET")));
        var extraction = new GraphExtractionService(graph);
        for (int attempt = 0; attempt < 2; attempt++) {
            String runScope = scopes.forGraphExtraction(companyId, request.scope().handoverId(), request.materialId());
            var result = extraction.extractAndSaveDraft(uri, token, runScope, "kg001-smoke", fixtureRequest, MATERIAL);
            assertEquals(2, result.saved().savedFactCount());
            assertTrue(result.saved().rejectedFacts().isEmpty());
            assertTrue(result.aiCalls().isEmpty());
        }

        var facts = graph.findDraft(request.scope());
        assertEquals(List.of("801", "802"), facts.stream().map(GraphPersistenceService.DraftFact::questionId).toList());
        assertEquals("1,200원", facts.getFirst().value());
        assertEquals("매월 말일", facts.getLast().value());
        assertEquals(List.of(
                new Source("7002", "단가표.xlsx", "2행", "2026-11-03", "material"),
                new Source("7003", "단가표.xlsx", "5행", "2026-11-03", "material")
        ), facts.getFirst().sources());
        assertEquals(List.of("7003"), facts.getLast().sources().stream().map(Source::chunkId).toList());
        assertEquals(List.of(2, 2, 3), counts(request.scope()));

        String wrongScope = scopes.forGraphExtraction(companyId, request.scope().handoverId(), "9999");
        var failure = assertThrows(RestClientResponseException.class, () ->
                extraction.extractAndSaveDraft(uri, token, wrongScope, "kg001-smoke", fixtureRequest, MATERIAL));
        assertEquals(403, failure.getStatusCode().value());
        assertEquals(List.of(2, 2, 3), counts(request.scope()));
    }

    @Test
    void leavesDraftEmptyWhenAiReturnsAnError() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/graph-extractions", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(502, -1);
            }
        });
        server.start();
        try {
            var extraction = new GraphExtractionService(graph);
            var failure = assertThrows(RestClientResponseException.class, () -> extraction.extractAndSaveDraft(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "test-service-token", "test-run-scope", "test-trace", request, MATERIAL));
            assertEquals(502, failure.getStatusCode().value());
            assertEquals(List.of(0, 0, 0), counts(request.scope()));
        } finally {
            server.stop(0);
        }
    }

    private static GraphExtractionRequest request(Scope scope) {
        return new GraphExtractionRequest(scope, "3001",
                List.of(new Chunk("7002", "한빛상사 단가 1,200원", "2행"),
                        new Chunk("7003", "한빛상사 단가 1,200원, 매월 말일 정산", "5행")),
                List.of(new Question("801", null, "주요 거래처 단가", true),
                        new Question("802", null, "정산 주기", true)));
    }

    private static List<Integer> counts(Scope scope) {
        var result = driver.executableQuery("""
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId})
                OPTIONAL MATCH (fact)-[link:SUPPORTED_BY]->(source:Chunk {companyId: $companyId, handoverId: $handoverId})
                RETURN count(DISTINCT fact) AS facts, count(DISTINCT source) AS chunks, count(link) AS links
                """).withParameters(Map.of("companyId", scope.companyId(), "handoverId", scope.handoverId()))
                .execute().records().getFirst();
        return List.of(result.get("facts").asInt(), result.get("chunks").asInt(), result.get("links").asInt());
    }
}
