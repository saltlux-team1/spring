package com.nagalge.domain.knowledge.service;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import org.neo4j.driver.Driver;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationFeature;

/** IAPI-002 추출 결과를 임시 그래프에 저장하고 JOB-03이 지울 자료를 찾는다. */
@Service
public class GraphPersistenceService {

    private static final TypeReference<Map<String, Object>> METADATA_TYPE = new TypeReference<>() { };

    private final Driver driver;
    private final ObjectMapper objectMapper;
    private final ObjectWriter canonicalJsonWriter;

    public GraphPersistenceService(Driver driver, ObjectMapper objectMapper) {
        this.driver = driver;
        this.objectMapper = objectMapper;
        this.canonicalJsonWriter = objectMapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    }

    public SaveResult saveDraft(GraphExtractionRequest request, GraphExtractionResponse response, MaterialSource material) {
        return saveDraft(request, response, material, false);
    }

    public SaveResult replaceMaterialDraft(
            GraphExtractionRequest request,
            GraphExtractionResponse response,
            MaterialSource material
    ) {
        return saveDraft(request, response, material, true);
    }

    public List<DraftFact> findDraft(Scope scope) {
        return driver.executableQuery("""
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId})
                      -[:SUPPORTED_BY]->(chunk:Chunk {companyId: $companyId, handoverId: $handoverId})
                WHERE chunk.materialId = fact.materialId
                WITH fact, chunk ORDER BY chunk.chunkId
                RETURN fact.factId AS factId, fact.materialId AS materialId, fact.questionId AS questionId,
                       fact.title AS item, fact.value AS value, fact.decidedOn AS decidedOn, fact.metadata AS metadata,
                       collect(chunk { .chunkId, .fileName, .location, .fileDate, .sourceKind }) AS sources
                ORDER BY questionId, factId
                """).withParameters(scopeParameters(scope)).execute().records().stream()
                .map(row -> new DraftFact(
                        row.get("factId").asString(),
                        row.get("materialId").asString(),
                        row.get("questionId").asString(),
                        row.get("item").asString(),
                        row.get("value").asString(),
                        row.get("decidedOn").asString(null),
                        objectMapper.readValue(row.get("metadata").asString(), METADATA_TYPE),
                        row.get("sources").asList(source -> new Source(
                                source.get("chunkId").asString(),
                                source.get("fileName").asString(),
                                source.get("location").asString(),
                                source.get("fileDate").asString(null),
                                source.get("sourceKind").asString()
                        ))
                ))
                .toList();
    }

    /** 작업본에 실제로 붙은 출처 안에서 자료 쪽 값에 대응하는 답변을 고른다. */
    public Optional<String> findDraftComparison(
            Scope scope, String questionId, String value, List<String> sourceChunkIds
    ) {
        var parameters = scopeParameters(scope);
        parameters.put("questionId", questionId);
        parameters.put("value", value);
        parameters.put("sourceChunkIds", sourceChunkIds);
        return driver.executableQuery("""
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId,
                                      questionId: $questionId, value: $value})
                      -[:SUPPORTED_BY]->(chunk:Chunk {companyId: $companyId, handoverId: $handoverId})
                WHERE chunk.materialId = fact.materialId
                WITH fact, collect(DISTINCT chunk.chunkId) AS chunkIds
                WHERE all(id IN chunkIds WHERE id IN $sourceChunkIds)
                RETURN fact.factId AS factId
                ORDER BY size(chunkIds) DESC, factId
                LIMIT 1
                """).withParameters(parameters).execute().records().stream()
                .map(record -> record.get("factId").asString())
                .findFirst();
    }

    /** 값이 같아도 다른 자료의 답변과 출처는 남도록 자료 ID로만 지운다. 이미 지운 자료면 아무것도 하지 않는다. */
    public void deleteMaterialDrafts(Scope scope, List<String> materialIds) {
        var parameters = scopeParameters(scope);
        parameters.put("materialIds", materialIds);
        driver.executableQuery("""
                MATCH (node:DraftFact|Chunk {companyId: $companyId, handoverId: $handoverId})
                WHERE node.materialId IN $materialIds
                DETACH DELETE node
                """).withParameters(parameters).execute();
    }

    public boolean hasMaterialDrafts(Scope scope, List<String> materialIds) {
        var parameters = scopeParameters(scope);
        parameters.put("materialIds", materialIds);
        return driver.executableQuery("""
                MATCH (node:DraftFact|Chunk {companyId: $companyId, handoverId: $handoverId})
                WHERE node.materialId IN $materialIds
                RETURN count(node) > 0 AS remaining
                """).withParameters(parameters).execute().records().getFirst().get("remaining").asBoolean();
    }

    private SaveResult saveDraft(
            GraphExtractionRequest request,
            GraphExtractionResponse response,
            MaterialSource material,
            boolean replace
    ) {
        Objects.requireNonNull(material, "material");
        Map<String, Chunk> chunksById = request.chunks().stream().collect(Collectors.toMap(Chunk::chunkId, chunk -> chunk));
        Set<String> questionIds = request.questions().stream().map(Question::questionId).collect(Collectors.toSet());
        var accepted = new TreeMap<String, Map<String, Object>>();
        var rejected = new ArrayList<RejectedFact>();

        for (Fact fact : Objects.requireNonNull(response.facts(), "facts")) {
            validateAndCollectFact(request.materialId(), material, fact, chunksById, questionIds, accepted, rejected);
        }

        // 교체 응답에 잘못된 사실이 있으면 기존 결과도 보존한다.
        if (replace && !rejected.isEmpty()) {
            return new SaveResult(0, List.copyOf(rejected));
        }
        if (replace || !accepted.isEmpty()) {
            writeDraftFacts(request, material, replace, accepted);
        }

        return new SaveResult(accepted.size(), List.copyOf(rejected));
    }

    private void validateAndCollectFact(
            String materialId,
            MaterialSource material,
            Fact fact,
            Map<String, Chunk> chunksById,
            Set<String> questionIds,
            Map<String, Map<String, Object>> accepted,
            List<RejectedFact> rejected
    ) {
        if (fact == null || fact.item() == null || fact.item().isBlank()
                || fact.value() == null || fact.value().isBlank()) {
            rejected.add(new RejectedFact(fact == null ? null : fact.questionId(), Rejection.INVALID_FACT));
            return;
        }
        if (!questionIds.contains(fact.questionId())) {
            rejected.add(new RejectedFact(fact.questionId(), Rejection.UNKNOWN_QUESTION));
            return;
        }

        List<String> sourceChunkIds = fact.sourceChunkIds();
        if (sourceChunkIds == null || sourceChunkIds.isEmpty()
                || sourceChunkIds.stream().anyMatch(chunkId -> chunkId == null || !chunksById.containsKey(chunkId))) {
            rejected.add(new RejectedFact(fact.questionId(), Rejection.INVALID_SOURCE));
            return;
        }

        String decidedOn;
        try {
            decidedOn = fact.decidedOn() == null
                    ? Objects.toString(material.fileDate(), null)
                    : LocalDate.parse(fact.decidedOn()).toString();
        } catch (DateTimeParseException e) {
            rejected.add(new RejectedFact(fact.questionId(), Rejection.INVALID_DATE));
            return;
        }

        List<String> distinctSourceIds = sourceChunkIds.stream().distinct().sorted().toList();
        String metadata = canonicalJsonWriter.writeValueAsString(Objects.requireNonNullElse(fact.metadata(), Map.of()));
        // IAPI-002 응답에 사실 ID가 없어 재시도와 출처 순서 변경에도 같은 ID를 계산한다.
        String factId = factId(canonicalJsonWriter.writeValueAsString(List.of(
                materialId, fact.questionId(), fact.item(), fact.value(),
                Objects.toString(fact.decidedOn(), ""), metadata, distinctSourceIds
        )));
        accepted.putIfAbsent(factId, toFactProperties(fact, factId, decidedOn, metadata, distinctSourceIds, chunksById));
    }

    private static Map<String, Object> toFactProperties(
            Fact fact,
            String factId,
            String decidedOn,
            String metadata,
            List<String> sourceChunkIds,
            Map<String, Chunk> chunksById
    ) {
        var properties = new HashMap<String, Object>();
        properties.put("factId", factId);
        properties.put("questionId", fact.questionId());
        properties.put("item", fact.item());
        properties.put("value", fact.value());
        properties.put("decidedOn", decidedOn);
        properties.put("metadata", metadata);
        properties.put("sources", sourceChunkIds.stream().map(chunkId -> Map.of(
                "chunkId", chunkId,
                "location", chunksById.get(chunkId).location()
        )).toList());
        return properties;
    }

    private void writeDraftFacts(
            GraphExtractionRequest request,
            MaterialSource material,
            boolean replace,
            Map<String, Map<String, Object>> accepted
    ) {
        var parameters = scopeParameters(request.scope());
        parameters.put("materialId", request.materialId());
        parameters.put("fileName", material.fileName());
        parameters.put("fileDate", Objects.toString(material.fileDate(), null));
        parameters.put("facts", List.copyOf(accepted.values()));
        parameters.put("factIds", List.copyOf(accepted.keySet()));
        parameters.put("replace", replace);

        driver.executableQuery("""
            CALL () {
                MATCH (prior:DraftFact {
                    companyId: $companyId, handoverId: $handoverId, materialId: $materialId
                })
                WHERE $replace AND NOT prior.factId IN $factIds
                DETACH DELETE prior
            }
            UNWIND $facts AS item
            WITH item ORDER BY item.factId
            MERGE (fact:DraftFact {
                companyId: $companyId, handoverId: $handoverId, factId: item.factId
            })
            SET fact:Fact, fact.questionId = item.questionId, fact.title = item.item,
                fact.value = item.value, fact.decidedOn = item.decidedOn, fact.metadata = item.metadata,
                fact.materialId = $materialId, fact.sourceKind = 'material'
            WITH fact, item
            UNWIND item.sources AS evidence
            WITH fact, evidence ORDER BY fact.factId, evidence.chunkId
            MERGE (chunk:Chunk {
                companyId: $companyId, handoverId: $handoverId, chunkId: evidence.chunkId
            })
            SET chunk.materialId = $materialId, chunk.fileName = $fileName,
                chunk.location = evidence.location, chunk.fileDate = $fileDate,
                chunk.sourceKind = 'material'
            MERGE (fact)-[:SUPPORTED_BY]->(chunk)
            """).withParameters(parameters).execute();
    }

    private static Map<String, Object> scopeParameters(Scope scope) {
        var parameters = new HashMap<String, Object>();
        parameters.put("companyId", scope.companyId());
        parameters.put("handoverId", scope.handoverId());
        return parameters;
    }

    private static String factId(String identity) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record MaterialSource(String fileName, LocalDate fileDate) {
        public MaterialSource {
            if (fileName == null || fileName.isBlank()) {
                throw new IllegalArgumentException("fileName is required");
            }
        }
    }

    public record SaveResult(
            int savedFactCount,
            List<RejectedFact> rejectedFacts
    ) { }

    public record RejectedFact(
            String questionId,
            Rejection reason
    ) { }

    public enum Rejection { INVALID_FACT, UNKNOWN_QUESTION, INVALID_SOURCE, INVALID_DATE }

    public record DraftFact(
            String factId,
            String materialId,
            String questionId,
            String item,
            String value,
            String decidedOn, // 자료에 날짜가 없으면 null
            Map<String, Object> metadata,
            List<Source> sources
    ) { }

    public record Source(
            String chunkId,
            String fileName,
            String location,
            String fileDate, // 파일 날짜를 모르면 null
            String sourceKind
    ) { }
}
