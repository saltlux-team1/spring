package com.nagalge.domain.knowledge.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import lombok.RequiredArgsConstructor;
import org.neo4j.driver.Driver;
import org.neo4j.driver.SimpleQueryRunner;
import org.neo4j.driver.Value;
import org.springframework.stereotype.Service;

/** JOB-05의 최신본 확정과 작업본 수정 결과를 임시 그래프에 기록한다. */
@Service
@RequiredArgsConstructor
public class GraphDraftUpdateService {

    private final Driver driver;

    public ApplyResult confirmLatest(Scope scope, LatestConfirmation confirmation) {
        return apply(scope, toLatestUpdate(confirmation));
    }

    /** JOB-05에서 회차의 최신본을 한 번에 반영한다. 더 최신 버전이 있으면 회차 전체를 취소한다. */
    public boolean confirmLatestRound(Scope scope, List<LatestConfirmation> confirmations) {
        if (confirmations.isEmpty()) return true;

        try (var session = driver.session(); var transaction = session.beginTransaction()) {
            for (LatestConfirmation confirmation : confirmations) {
                if (apply(transaction, scope, toLatestUpdate(confirmation)) == ApplyResult.STALE) return false;
            }
            transaction.commit();
            return true;
        }
    }

    public ApplyResult applyWorkEdit(Scope scope, WorkEdit edit) {
        String value = edit.value().isBlank() ? "" : edit.value();
        List<FactLink> links = value.isEmpty() || edit.materialFactId() == null
                ? List.of() : List.of(new FactLink(edit.materialFactId(), Role.COMPARISON));
        return apply(scope, new DraftUpdate(Kind.WORK_EDIT, edit.questionId(), edit.savedVersion(),
                edit.workItemId(), edit.authorId(), value, links));
    }

    public Optional<LatestSelection> findLatest(Scope scope, String latestItemId) {
        return findAppliedChange(scope, Kind.LATEST_CONFIRMATION, latestItemId).flatMap(change -> change.facts().stream()
                .filter(fact -> fact.role() == Role.LATEST)
                .findFirst()
                .map(latest -> new LatestSelection(change.savedVersion(), latest.material(),
                        change.facts().stream().filter(fact -> fact.role() == Role.PREVIOUS)
                                .map(ReferencedFact::material).toList())));
    }

    public Optional<DraftWorkAnswer> findWorkEdit(Scope scope, String questionId) {
        return findAppliedChange(scope, Kind.WORK_EDIT, questionId)
                .filter(change -> !change.value().isEmpty())
                .map(change -> new DraftWorkAnswer(change.savedVersion(), change.value(),
                        new AuthorSource(change.workItemId(), change.authorId()),
                        change.facts().stream().map(ReferencedFact::material)
                                .filter(material -> !material.value().equals(change.value())).findFirst()));
    }

    private static DraftUpdate toLatestUpdate(LatestConfirmation confirmation) {
        var links = confirmation.candidateFactIds().stream().map(factId -> new FactLink(
                factId, factId.equals(confirmation.selectedFactId()) ? Role.LATEST : Role.PREVIOUS
        )).toList();
        return new DraftUpdate(Kind.LATEST_CONFIRMATION, confirmation.latestItemId(), confirmation.savedVersion(),
                null, null, null, links);
    }

    private ApplyResult apply(Scope scope, DraftUpdate update) {
        try (var session = driver.session()) {
            return session.executeWrite(transaction -> apply(transaction, scope, update));
        }
    }

    private static ApplyResult apply(SimpleQueryRunner transaction, Scope scope, DraftUpdate update) {
        long savedVersion = update.savedVersion();
        if (savedVersion < 0) throw new IllegalArgumentException("savedVersion must be nonnegative");

        var parameters = writeParameters(scope, update);
        // 동시 실행과 늦게 도착한 작업도 같은 대상을 잠근 뒤 저장 버전을 비교한다.
        long current = transaction.run("""
                MERGE (change:DraftGraphUpdate {
                    companyId: $companyId, handoverId: $handoverId, kind: $kind, targetId: $targetId
                })
                SET change.writeVersion = coalesce(change.writeVersion, 0) + 1
                RETURN coalesce(change.savedVersion, -1) AS savedVersion
                """, parameters).single().get("savedVersion").asLong();
        if (current > savedVersion) return ApplyResult.STALE;
        if (current == savedVersion) return ApplyResult.ALREADY_APPLIED;

        int expectedCount = update.links().size();
        if (expectedCount > 0) {
            validateDraftEvidence(transaction, parameters, update.kind(), update.targetId(), expectedCount);
        }
        replaceDraftEvidence(transaction, parameters, expectedCount);
        return ApplyResult.APPLIED;
    }

    private static Map<String, Object> writeParameters(Scope scope, DraftUpdate update) {
        var parameters = parameters(scope, update.kind(), update.targetId());
        parameters.put("savedVersion", update.savedVersion());
        parameters.put("workItemId", update.workItemId());
        parameters.put("authorId", update.authorId());
        parameters.put("value", update.value());
        parameters.put("links", update.links().stream()
                .map(link -> Map.of("factId", link.factId(), "role", link.role().name())).toList());
        return parameters;
    }

    private static void validateDraftEvidence(
            SimpleQueryRunner transaction,
            Map<String, Object> parameters,
            Kind kind,
            String targetId,
            int expectedCount
    ) {
        var verified = transaction.run("""
                UNWIND $links AS link
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId, factId: link.factId})
                WHERE EXISTS {
                    MATCH (fact)-[:SUPPORTED_BY]->(chunk:Chunk {
                        companyId: $companyId, handoverId: $handoverId, materialId: fact.materialId
                    })
                }
                RETURN count(DISTINCT fact) AS facts, collect(DISTINCT fact.questionId) AS questions
                """, parameters).single();
        List<String> questionIds = verified.get("questions").asList(Value::asString);
        if (verified.get("facts").asInt() != expectedCount || questionIds.size() != 1
                || (kind == Kind.WORK_EDIT && !questionIds.getFirst().equals(targetId))) {
            throw new IllegalArgumentException("Draft evidence must be valid and belong to the same question and scope");
        }
    }

    private static void replaceDraftEvidence(
            SimpleQueryRunner transaction,
            Map<String, Object> parameters,
            int expectedCount
    ) {
        int linked = transaction.run("""
                MATCH (change:DraftGraphUpdate {
                    companyId: $companyId, handoverId: $handoverId, kind: $kind, targetId: $targetId
                })
                SET change.savedVersion = $savedVersion, change.workItemId = $workItemId,
                    change.authorId = $authorId, change.value = $value
                WITH change
                OPTIONAL MATCH (change)-[prior:DRAFT_EVIDENCE]->(:DraftFact {
                    companyId: $companyId, handoverId: $handoverId
                })
                WITH change, collect(prior) AS oldLinks
                FOREACH (prior IN oldLinks | DELETE prior)
                WITH change
                UNWIND $links AS link
                MATCH (fact:DraftFact {companyId: $companyId, handoverId: $handoverId, factId: link.factId})
                WHERE EXISTS {
                    MATCH (fact)-[:SUPPORTED_BY]->(chunk:Chunk {
                        companyId: $companyId, handoverId: $handoverId, materialId: fact.materialId
                    })
                }
                MERGE (change)-[:DRAFT_EVIDENCE {role: link.role}]->(fact)
                RETURN count(fact) AS linked
                """, parameters).single().get("linked").asInt();
        if (linked != expectedCount) {
            throw new IllegalStateException("Draft evidence changed while applying the update");
        }
    }

    private Optional<AppliedChange> findAppliedChange(Scope scope, Kind kind, String targetId) {
        return driver.executableQuery("""
                MATCH (change:DraftGraphUpdate {
                    companyId: $companyId, handoverId: $handoverId, kind: $kind, targetId: $targetId
                })
                OPTIONAL MATCH (change)-[link:DRAFT_EVIDENCE]->(fact:DraftFact {
                    companyId: $companyId, handoverId: $handoverId
                })
                OPTIONAL MATCH (fact)-[:SUPPORTED_BY]->(chunk:Chunk {
                    companyId: $companyId, handoverId: $handoverId, materialId: fact.materialId
                })
                WITH change, link, fact, chunk ORDER BY chunk.chunkId
                WITH change, link, fact, collect(chunk { .chunkId, .fileName, .location, .fileDate, .sourceKind }) AS sources
                ORDER BY fact.factId
                RETURN change.savedVersion AS savedVersion, change.value AS value, change.workItemId AS workItemId,
                       change.authorId AS authorId, collect(fact { .factId, .value, .decidedOn, role: link.role,
                           sources: sources }) AS facts
                """).withParameters(parameters(scope, kind, targetId)).execute().records().stream().findFirst()
                .map(row -> new AppliedChange(row.get("savedVersion").asLong(), row.get("value").asString(null),
                        row.get("workItemId").asString(null), row.get("authorId").asString(null),
                        row.get("facts").asList(GraphDraftUpdateService::toReferencedFact).stream()
                                .filter(fact -> !fact.material().sources().isEmpty()).toList()));
    }

    private static ReferencedFact toReferencedFact(Value fact) {
        var sources = fact.get("sources").asList(source -> new Source(
                source.get("chunkId").asString(), source.get("fileName").asString(),
                source.get("location").asString(), source.get("fileDate").asString(null),
                source.get("sourceKind").asString()
        ));
        var material = new MaterialValue(fact.get("factId").asString(), fact.get("value").asString(),
                fact.get("decidedOn").asString(null), sources);
        return new ReferencedFact(Role.valueOf(fact.get("role").asString()), material);
    }

    private static Map<String, Object> parameters(Scope scope, Kind kind, String targetId) {
        requireText(targetId, "targetId");
        return new HashMap<>(Map.of(
                "companyId", scope.companyId(), "handoverId", scope.handoverId(),
                "kind", kind.name(), "targetId", targetId
        ));
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }

    public record LatestConfirmation(
            String latestItemId, long savedVersion, String selectedFactId, List<String> candidateFactIds
    ) {
        public LatestConfirmation {
            requireText(latestItemId, "latestItemId");
            requireText(selectedFactId, "selectedFactId");
            candidateFactIds = List.copyOf(candidateFactIds).stream().distinct().sorted().toList();
            if (!candidateFactIds.contains(selectedFactId)) {
                throw new IllegalArgumentException("The selected fact must be a candidate");
            }
        }
    }

    public record WorkEdit(
            String questionId, String workItemId, long savedVersion, String authorId, String value, String materialFactId
    ) {
        public WorkEdit {
            requireText(questionId, "questionId");
            requireText(workItemId, "workItemId");
            requireText(authorId, "authorId");
            Objects.requireNonNull(value, "value");
        }
    }

    public enum ApplyResult { APPLIED, ALREADY_APPLIED, STALE }

    public record LatestSelection(long savedVersion, MaterialValue latest, List<MaterialValue> previous) { }

    public record DraftWorkAnswer(
            long savedVersion, String value, AuthorSource source, Optional<MaterialValue> materialComparison
    ) { }

    public record AuthorSource(String workItemId, String authorId) { }

    public record MaterialValue(String factId, String value, String decidedOn, List<Source> sources) { }

    private enum Kind { LATEST_CONFIRMATION, WORK_EDIT }

    private enum Role { LATEST, PREVIOUS, COMPARISON }

    private record FactLink(String factId, Role role) { }

    private record DraftUpdate(
            Kind kind,
            String targetId,
            long savedVersion,
            String workItemId,   // 최신본 확정에는 작업본과 작성자가 없다
            String authorId,
            String value,        // 최신본 확정에는 자료의 값을 사용한다
            List<FactLink> links
    ) { }

    private record ReferencedFact(Role role, MaterialValue material) { }

    private record AppliedChange(
            long savedVersion, String value, String workItemId, String authorId, List<ReferencedFact> facts
    ) { }
}
