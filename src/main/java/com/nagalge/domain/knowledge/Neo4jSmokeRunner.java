package com.nagalge.domain.knowledge;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("neo4j-smoke")
public class Neo4jSmokeRunner implements CommandLineRunner {

    private final GraphPersistenceService graph;
    private final ObjectMapper json;

    public Neo4jSmokeRunner(GraphPersistenceService graph, ObjectMapper json) {
        this.graph = graph;
        this.json = json;
    }

    @Override
    public void run(String... args) throws IOException {
        var request = new GraphExtractionRequest(
                new Scope("11", "502"),
                "3001",
                List.of(
                        new Chunk("7002", "한빛상사 단가 1,200원", "2행"),
                        new Chunk("7003", "한빛상사 단가 1,200원, 매월 말일 정산", "5행")
                ),
                List.of(
                        new Question("801", null, "주요 거래처 단가", true),
                        new Question("802", null, "정산 주기", true)
                )
        );
        GraphExtractionResponse response;
        try (var sample = new ClassPathResource("neo4j-smoke/graph-extraction-response.json").getInputStream()) {
            response = json.readValue(sample, GraphExtractionResponse.class);
        }

        var material = new MaterialSource("단가표.xlsx", LocalDate.of(2026, 11, 3));
        var result = graph.saveDraft(request, response, material);
        System.out.printf("savedCount=%d | rejectedCount=%d%n", result.savedFactCount(), result.rejectedFacts().size());
        for (var fact : graph.findDraft(request.scope())) {
            System.out.printf("questionId=%s | %s = %s | 출처: %s%n",
                    fact.questionId(), fact.item(), fact.value(), fact.sources());
        }
    }
}
