package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.repository.ChunkRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.material.service.MaterialGraphExtractor;
import com.nagalge.domain.material.service.MaterialRoundService;
import com.nagalge.global.security.RunScopes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;

/** JOB-02에서 자료 조각과 문항을 IAPI-002로 보내고 그 결과를 현재 작업의 그래프에 저장한다. */
@Component
@ConditionalOnProperty(
        name = {"nagalge.material.enabled", "nagalge.material.graph-extraction-enabled"},
        havingValue = "true"
)
public class Job02GraphExtractor implements MaterialGraphExtractor {
    private final ChunkRepository chunkRepository;
    private final JdbcClient jdbcClient;
    private final GraphExtractionService graphExtractionService;
    private final MaterialRoundService materialRoundService;
    private final RunScopes runScopes;
    private final ObjectMapper objectMapper;
    private final URI aiServer;
    private final String serviceToken;

    public Job02GraphExtractor(
            ChunkRepository chunkRepository,
            JdbcClient jdbcClient,
            GraphExtractionService graphExtractionService,
            MaterialRoundService materialRoundService,
            RunScopes runScopes,
            ObjectMapper objectMapper,
            @Value("${nagalge.ai.base-url}") URI aiServer,
            @Value("${nagalge.internal.backend-service-token}") String serviceToken
    ) {
        this.chunkRepository = chunkRepository;
        this.jdbcClient = jdbcClient;
        this.graphExtractionService = graphExtractionService;
        this.materialRoundService = materialRoundService;
        this.runScopes = runScopes;
        this.objectMapper = objectMapper;
        this.aiServer = aiServer;
        this.serviceToken = serviceToken;
    }

    @Override
    public void extract(MaterialJob job, MaterialSource material) {
        String companyId = Long.toString(job.companyId());
        String handoverId = Long.toString(job.handoverId());
        String materialId = Long.toString(job.materialId());
        List<Chunk> sourceChunks = chunkRepository.findForGraph(job.companyId(), job.handoverId(), job.materialId())
                .stream()
                .map(chunk -> new Chunk(Long.toString(chunk.id()), chunk.content(), chunk.location()))
                .toList();
        var request = new GraphExtractionRequest(new Scope(companyId, handoverId), materialId,
                sourceChunks, findQuestions(job));
        String traceId = "material-" + job.id() + "-" + job.attempts();
        GraphExtractionResponse response = requestExtraction(request, traceId);

        materialRoundService.saveGraph(job, request, response, material, toAiCalls(response));
    }

    private GraphExtractionResponse requestExtraction(GraphExtractionRequest request, String traceId) {
        try {
            Scope scope = request.scope();
            String runScope = runScopes.forGraphExtraction(scope.companyId(), scope.handoverId(), request.materialId());
            return graphExtractionService.extract(aiServer, serviceToken, runScope, traceId, request);
        } catch (RestClientResponseException e) {
            throw MaterialProcessException.aiRejected(e, objectMapper);
        } catch (ResourceAccessException e) {
            throw MaterialProcessException.aiConnectionFailed(e);
        } catch (RestClientException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
    }

    private List<AiCall> toAiCalls(GraphExtractionResponse response) {
        try {
            return response.aiCalls().stream().map(call -> objectMapper.convertValue(call, AiCall.class)).toList();
        } catch (IllegalArgumentException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
    }

    private List<Question> findQuestions(MaterialJob job) {
        return jdbcClient.sql("""
                        select id, section_name, question_text, is_required from handover_questions
                        where company_id = :companyId and handover_id = :handoverId
                        order by section_order, question_order
                        """)
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .query((row, index) -> new Question(Long.toString(row.getLong("id")),
                        row.getString("section_name"), row.getString("question_text"), row.getBoolean("is_required")))
                .list();
    }
}
