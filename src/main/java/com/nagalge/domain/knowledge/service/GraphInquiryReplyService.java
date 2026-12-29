package com.nagalge.domain.knowledge.service;

import static com.nagalge.domain.knowledge.service.GraphApprovalService.LOCK_REVISION;
import static com.nagalge.domain.knowledge.service.GraphApprovalService.fingerprint;
import static com.nagalge.domain.knowledge.service.GraphApprovalService.revisionParameters;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import lombok.RequiredArgsConstructor;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** API-049에서 문의 답변을 포함하는 새 승인 그래프 버전을 준비한다. */
@Service
@RequiredArgsConstructor
public class GraphInquiryReplyService {

    private static final String PUBLISHED_REPLIES = """
            MATCH (version:ApprovedGraphVersion {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision, published: true
            })-[:HAS_INQUIRY_REPLY]->(reply:ApprovedInquiryReply {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
            })
            """;

    private static final String REPLY_FIELDS = """
            RETURN reply.inquiryId AS inquiryId, reply.question AS question, reply.answer AS answer,
                   reply.answeredBy AS answeredBy, reply.answeredAt AS answeredAt, reply.sourceKind AS sourceKind
            """;

    private static final String TRANSITION = """
            MATCH (base:ApprovedGraphVersion {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $baseRevision, published: true
            }), (destination:ApprovedGraphVersion {
                companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision
            })
            """;

    private final Driver driver;
    private final ObjectMapper objectMapper;

    public UUID prepareReply(Scope scope, UUID baseRevision, UUID nextRevision, InquiryReply reply) {
        var baseParameters = revisionParameters(scope, baseRevision);
        baseParameters.put("inquiryId", reply.inquiryId());
        var parameters = revisionParameters(scope, nextRevision);
        parameters.put("baseRevision", baseRevision.toString());
        parameters.put("fingerprint", fingerprint(objectMapper.writeValueAsString(List.of(
                baseRevision.toString(), reply.inquiryId(), reply.question(), reply.answer(),
                reply.answeredBy(), reply.answeredAt().toString()
        ))));
        parameters.put("reply", toReplyFields(reply));

        try (var session = driver.session()) {
            return session.executeWrite(transaction -> {
                // 같은 승인본에서 여러 후속 버전이 만들어지지 않도록 기존 버전을 먼저 잠근다.
                var base = transaction.run(LOCK_REVISION, baseParameters).list();
                if (base.isEmpty() || !base.getFirst().get("published").asBoolean()) {
                    throw new IllegalStateException(
                            "A published graph revision is required before responding to an inquiry");
                }

                var completed = transaction.run(PUBLISHED_REPLIES + "WHERE reply.inquiryId = $inquiryId\n" + REPLY_FIELDS,
                        baseParameters).list();
                if (!completed.isEmpty()) {
                    if (!toInquiryEvidence(completed.getFirst()).reply().equals(reply)) {
                        throw new IllegalStateException("A completed inquiry reply cannot be changed");
                    }
                    return baseRevision;
                }

                var successor = transaction.run("""
                        MATCH (destination:ApprovedGraphVersion {
                            companyId: $companyId, handoverId: $handoverId, baseGraphRevision: $baseRevision
                        })
                        RETURN destination.graphRevision AS revision, destination.fingerprint AS fingerprint
                        """, parameters).list();
                if (!successor.isEmpty()) {
                    var existing = successor.getFirst();
                    if (!existing.get("fingerprint").asString().equals(parameters.get("fingerprint"))) {
                        throw new IllegalStateException(
                                "The base revision already has a successor; complete or reload it first");
                    }
                    return UUID.fromString(existing.get("revision").asString());
                }
                if (baseRevision.equals(nextRevision)) {
                    throw new IllegalArgumentException("An inquiry reply requires a new graph revision");
                }

                transaction.run("""
                        CREATE (:ApprovedGraphVersion {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            baseGraphRevision: $baseRevision, published: false, fingerprint: $fingerprint
                        })
                        """, parameters).consume();

                transaction.run(TRANSITION + """
                        MATCH (base)-[:HAS_APPROVED_FACT]->(previous:ApprovedFact {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $baseRevision
                        })-[evidence:APPROVED_EVIDENCE]->(source:ApprovedSource {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $baseRevision
                        })
                        MERGE (fact:ApprovedFact {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            questionId: previous.questionId
                        })
                        SET fact = previous { .*, graphRevision: $graphRevision }
                        MERGE (destination)-[:HAS_APPROVED_FACT]->(fact)
                        MERGE (copy:ApprovedSource {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            kind: source.kind, sourceId: source.sourceId
                        })
                        SET copy = source { .*, graphRevision: $graphRevision }
                        MERGE (fact)-[:APPROVED_EVIDENCE {target: evidence.target}]->(copy)
                        """, parameters).consume();

                transaction.run(TRANSITION + """
                        OPTIONAL MATCH (base)-[:HAS_INQUIRY_REPLY]->(previous:ApprovedInquiryReply {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $baseRevision
                        })
                        WITH destination, collect(previous { .inquiryId, .question, .answer, .answeredBy, .answeredAt })
                             + [$reply] AS replies
                        UNWIND replies AS entry
                        CREATE (copy:ApprovedInquiryReply {
                            companyId: $companyId, handoverId: $handoverId, graphRevision: $graphRevision,
                            inquiryId: entry.inquiryId, question: entry.question, answer: entry.answer,
                            answeredBy: entry.answeredBy, answeredAt: entry.answeredAt, sourceKind: 'inquiry'
                        })
                        CREATE (destination)-[:HAS_INQUIRY_REPLY]->(copy)
                        """, parameters).consume();
                return nextRevision;
            });
        }
    }

    public List<InquiryEvidence> findPublishedReplies(Scope scope, UUID graphRevision) {
        return driver.executableQuery(PUBLISHED_REPLIES + REPLY_FIELDS + "ORDER BY inquiryId")
                .withParameters(revisionParameters(scope, graphRevision)).execute().records().stream()
                .map(GraphInquiryReplyService::toInquiryEvidence).toList();
    }

    private static Map<String, String> toReplyFields(InquiryReply reply) {
        return Map.of(
                "inquiryId", reply.inquiryId(),
                "question", reply.question(),
                "answer", reply.answer(),
                "answeredBy", reply.answeredBy(),
                "answeredAt", reply.answeredAt().toString()
        );
    }

    private static InquiryEvidence toInquiryEvidence(Record row) {
        var reply = new InquiryReply(row.get("inquiryId").asString(), row.get("question").asString(),
                row.get("answer").asString(), row.get("answeredBy").asString(),
                Instant.parse(row.get("answeredAt").asString()));
        return new InquiryEvidence(reply, row.get("sourceKind").asString());
    }

    public record InquiryReply(
            String inquiryId,
            String question,
            String answer,
            String answeredBy,
            Instant answeredAt
    ) {
        public InquiryReply {
            requireText(inquiryId, "inquiryId");
            requireText(question, "question");
            requireText(answer, "answer");
            requireText(answeredBy, "answeredBy");
            Objects.requireNonNull(answeredAt, "answeredAt");
        }
    }

    public record InquiryEvidence(InquiryReply reply, String sourceKind) { }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
