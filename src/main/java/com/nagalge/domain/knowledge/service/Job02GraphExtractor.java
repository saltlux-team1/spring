package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.material.repository.ChunkRepository;
import com.nagalge.domain.material.repository.ChunkRepository.AiCall;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.material.service.MaterialGraphExtractor;
import com.nagalge.domain.material.service.MaterialProcessException;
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

@Component
@ConditionalOnProperty(name = {"nagalge.material.enabled", "nagalge.material.graph-extraction-enabled"}, havingValue = "true")
public class Job02GraphExtractor implements MaterialGraphExtractor {
    private final ChunkRepository chunks;
    private final JdbcClient jdbc;
    private final GraphExtractionService extraction;
    private final MaterialRoundService round;
    private final RunScopes scopes;
    private final ObjectMapper json;
    private final URI aiServer;
    private final String serviceToken;

    public Job02GraphExtractor(ChunkRepository chunks, JdbcClient jdbc, GraphExtractionService extraction,
                               MaterialRoundService round, RunScopes scopes, ObjectMapper json,
                               @Value("${nagalge.ai.base-url}") URI aiServer,
                               @Value("${nagalge.internal.backend-service-token}") String serviceToken) {
        this.chunks = chunks;
        this.jdbc = jdbc;
        this.extraction = extraction;
        this.round = round;
        this.scopes = scopes;
        this.json = json;
        this.aiServer = aiServer;
        this.serviceToken = serviceToken;
    }

    @Override
    public void extract(MaterialJob job, MaterialSource material) {
        String companyId = Long.toString(job.companyId());
        String handoverId = Long.toString(job.handoverId());
        String materialId = Long.toString(job.materialId());
        List<Chunk> sourceChunks = chunks.findForGraph(job.companyId(), job.handoverId(), job.materialId()).stream()
                .map(chunk -> new Chunk(Long.toString(chunk.id()), chunk.content(), chunk.location()))
                .toList();
        var request = new GraphExtractionRequest(new Scope(companyId, handoverId), materialId,
                sourceChunks, questions(job));
        String traceId = "material-" + job.id() + "-" + job.attempts();
        GraphExtractionResponse response;
        try {
            String runScope = scopes.forGraphExtraction(companyId, handoverId, materialId);
            response = extraction.extract(aiServer, serviceToken, runScope, traceId, request);
        } catch (RestClientResponseException e) {
            throw MaterialProcessException.aiRejected(e, json);
        } catch (ResourceAccessException e) {
            throw MaterialProcessException.aiConnectionFailed(e);
        } catch (RestClientException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
        List<AiCall> calls;
        try {
            calls = response.aiCalls().stream().map(call -> json.convertValue(call, AiCall.class)).toList();
        } catch (IllegalArgumentException e) {
            throw MaterialProcessException.invalidAiOutput();
        }
        round.saveGraph(job, request, response, material, calls);
    }

    private List<Question> questions(MaterialJob job) {
        return jdbc.sql("""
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
