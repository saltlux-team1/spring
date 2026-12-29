package com.nagalge.domain.knowledge.service;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Citation;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Item;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import lombok.RequiredArgsConstructor;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** API-036의 그래프 버전을 준비하고 공개된 승인본과 근거를 조회한다. */
@Service
@RequiredArgsConstructor
public class GraphApprovalService {

    static final String LOCK_REVISION = """
            MATCH (revision:ApprovedGraphVersion {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
            })
            SET revision.writeVersion = coalesce(revision.writeVersion, 0) + 1
            RETURN revision.published AS published
            """;

    private static final String PUBLISHED_EVIDENCE = """
            MATCH (revision:ApprovedGraphVersion {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision, published: true
            })-[:HAS_APPROVED_FACT]->(fact:ApprovedFact {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
            })-[citation:APPROVED_EVIDENCE]->(source:ApprovedSource {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
            })
            """;

    private final Driver driver;
    private final ObjectMapper objectMapper;

    public void prepare(Scope scope, UUID graphRevision, GraphApprovalSnapshot snapshot) {
        var parameters = revisionParameters(scope, graphRevision);
        parameters.put("fingerprint", fingerprint(objectMapper.writeValueAsString(snapshot)));
        parameters.put("items", toFactRows(snapshot));
        try (var session = driver.session()) {
            session.executeWriteWithoutResult(transaction -> {
                // 같은 버전의 준비·공개·되돌리기가 엇갈리지 않도록 버전을 먼저 잠근다.
                var revision = transaction.run("""
                        MERGE (revision:ApprovedGraphVersion {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
                        })
                        ON CREATE SET revision.published = false, revision.fingerprint = $fingerprint
                        SET revision.writeVersion = coalesce(revision.writeVersion, 0) + 1
                        RETURN revision.fingerprint AS fingerprint, revision.published AS published
                        """, parameters).single();
                if (!revision.get("fingerprint").asString().equals(parameters.get("fingerprint"))) {
                    throw new IllegalStateException("The graph revision already has different approval content");
                }
                if (revision.get("published").asBoolean()) {
                    return;
                }

                transaction.run("""
                        MATCH (revision:ApprovedGraphVersion {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
                        })
                        UNWIND $items AS item
                        MERGE (fact:ApprovedFact {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            questionId: item.questionId
                        })
                        SET fact.title = item.title, fact.value = item.value, fact.materialValue = item.materialValue
                        MERGE (revision)-[:HAS_APPROVED_FACT]->(fact)
                        WITH fact, item
                        UNWIND item.citations AS citation
                        MERGE (source:ApprovedSource {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            kind: citation.kind, sourceId: citation.sourceId
                        })
                        SET source.fileName = citation.fileName, source.location = citation.location,
                            source.date = citation.date
                        MERGE (fact)-[:APPROVED_EVIDENCE {target: citation.target}]->(source)
                        """, parameters).consume();
            });
        }
    }

    /** 호출부가 승인본과 연결할 그래프 버전을 공개한다. */
    public void publish(Scope scope, UUID graphRevision) {
        var parameters = revisionParameters(scope, graphRevision);
        try (var session = driver.session()) {
            session.executeWriteWithoutResult(transaction -> {
                if (transaction.run(LOCK_REVISION, parameters).list().isEmpty()) {
                    throw new IllegalStateException("No prepared graph revision to publish");
                }
                transaction.run("""
                        MATCH (revision:ApprovedGraphVersion {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
                        })
                        SET revision.published = true
                        """, parameters).consume();
            });
        }
    }

    public boolean rollbackPending(Scope scope, UUID graphRevision) {
        var parameters = revisionParameters(scope, graphRevision);
        try (var session = driver.session()) {
            return session.executeWrite(transaction -> {
                var revisions = transaction.run(LOCK_REVISION, parameters).list();
                if (revisions.isEmpty() || revisions.getFirst().get("published").asBoolean()) {
                    return false;
                }
                transaction.run("""
                        MATCH (node {companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision})
                        WHERE node:ApprovedGraphVersion OR node:ApprovedFact OR node:ApprovedSource
                           OR node:ApprovedInquiryReply
                        DETACH DELETE node
                        """, parameters).consume();
                return true;
            });
        }
    }

    public List<Item> findPublished(Scope scope, UUID graphRevision) {
        return driver.executableQuery(PUBLISHED_EVIDENCE + """
                RETURN fact.questionId AS questionId, fact.title AS title, fact.value AS value,
                       fact.materialValue AS materialValue, collect(source {
                           .kind, .sourceId, .fileName, .location, .date, target: citation.target
                       }) AS citations
                ORDER BY questionId
                """).withParameters(revisionParameters(scope, graphRevision)).execute().records().stream()
                .map(row -> new Item(
                        row.get("questionId").asString(),
                        row.get("title").asString(),
                        row.get("value").asString(),
                        row.get("materialValue").asString(null),
                        row.get("citations").asList(source -> new Citation(
                                Target.valueOf(source.get("target").asString()),
                                Kind.valueOf(source.get("kind").asString()),
                                source.get("sourceId").asString(),
                                source.get("fileName").asString(null),
                                source.get("location").asString(null),
                                source.get("date").asString(null)
                        ))
                )).toList();
    }

    public Optional<ApprovedAnswer> findPublishedAnswer(Scope scope, UUID graphRevision, String questionId) {
        if (questionId == null || questionId.isBlank()) {
            throw new IllegalArgumentException("questionId is required");
        }
        var parameters = revisionParameters(scope, graphRevision);
        parameters.put("questionId", questionId);
        return driver.executableQuery(PUBLISHED_EVIDENCE + """
                WHERE fact.questionId = $questionId AND citation.target = 'CONTENT'
                WITH fact, source ORDER BY source.kind, source.sourceId
                RETURN fact.questionId AS questionId, fact.title AS title, fact.value AS value,
                       collect(source { .kind, .sourceId, .fileName, .location, .date }) AS sources
                """).withParameters(parameters).execute().records().stream().findFirst()
                .map(GraphApprovalService::toApprovedAnswer);
    }

    public record ApprovedAnswer(
            String questionId,
            String title,
            String value,
            List<AnswerSource> sources
    ) { }

    public record AnswerSource(
            Kind kind,
            String sourceId,
            String fileName, // 작성자 근거는 파일 정보가 없어 null
            String location,
            String date // 결정 날짜를 모르면 null
    ) { }

    private static ApprovedAnswer toApprovedAnswer(Record row) {
        return new ApprovedAnswer(
                row.get("questionId").asString(),
                row.get("title").asString(),
                row.get("value").asString(),
                row.get("sources").asList(source -> new AnswerSource(
                        Kind.valueOf(source.get("kind").asString()),
                        source.get("sourceId").asString(),
                        source.get("fileName").asString(null),
                        source.get("location").asString(null),
                        source.get("date").asString(null)
                ))
        );
    }

    private static List<Map<String, Object>> toFactRows(GraphApprovalSnapshot snapshot) {
        var sourceMetadata = new HashMap<List<String>, Map<String, Object>>();
        var facts = new ArrayList<Map<String, Object>>();
        for (Item item : snapshot.items()) {
            var citations = new ArrayList<Map<String, Object>>();
            for (Citation citation : item.citations()) {
                Map<String, Object> source = new HashMap<>();
                source.put("kind", citation.kind().name());
                source.put("sourceId", citation.sourceId());
                source.put("fileName", citation.fileName());
                source.put("location", citation.location());
                source.put("date", citation.date());
                var existing = sourceMetadata.putIfAbsent(List.of(citation.kind().name(), citation.sourceId()), source);
                if (existing != null && !existing.equals(source)) {
                    throw new IllegalArgumentException("A source has conflicting locations or dates in the approval");
                }
                Map<String, Object> relation = new HashMap<>(source);
                relation.put("target", citation.target().name());
                citations.add(relation);
            }
            Map<String, Object> row = new HashMap<>();
            row.put("questionId", item.questionId());
            row.put("title", item.title());
            row.put("value", item.value());
            row.put("materialValue", item.materialValue());
            row.put("citations", citations);
            facts.add(row);
        }
        return facts;
    }

    static Map<String, Object> revisionParameters(Scope scope, UUID graphRevision) {
        return new HashMap<>(Map.of(
                "companyId", scope.companyId(),
                "handoverId", scope.handoverId(),
                "graphRevision", graphRevision.toString()
        ));
    }

    static String fingerprint(String snapshot) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
