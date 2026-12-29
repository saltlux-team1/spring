package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.evidence.dto.EvidenceDto.Candidate;
import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceKind;
import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceRef;
import com.nagalge.domain.evidence.dto.EvidenceDto.Source;
import com.nagalge.domain.evidence.dto.EvidenceDto.SourceKind;
import com.nagalge.domain.evidence.repository.EvidenceRepository;
import com.nagalge.domain.evidence.repository.EvidenceRepository.ChunkRow;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class ApprovedEvidenceService {
    private final EvidenceRepository repository;
    private final GraphApprovalService graph;

    public ApprovedEvidenceService(EvidenceRepository repository, GraphApprovalService graph) {
        this.repository = repository;
        this.graph = graph;
    }

    public record ApprovedCandidate(Candidate candidate, String label) {}

    public Map<EvidenceRef, ApprovedCandidate> find(long companyId, long handoverId, long documentId) {
        try {
            var revision = repository.findDocumentGraphRevision(companyId, handoverId, documentId);
            if (revision == null) return Map.of();

            var scope = new Scope(Long.toString(companyId), Long.toString(handoverId));
            var items = graph.findPublished(scope, revision);
            if (items.isEmpty()) return Map.of();

            var questionIds = items.stream().map(item -> positiveId(item.questionId()))
                    .filter(Objects::nonNull).distinct().toList();
            var validQuestions = questionIds.isEmpty() ? Set.<Long>of()
                    : Set.copyOf(repository.findQuestionIds(companyId, handoverId, questionIds));
            var candidates = new LinkedHashMap<EvidenceRef, ApprovedCandidate>();
            for (var item : items) {
                Long questionId = positiveId(item.questionId());
                if (questionId == null || !validQuestions.contains(questionId)) continue;
                var ref = new EvidenceRef(EvidenceKind.approved_item, item.questionId());
                var candidate = new Candidate(ref, item.title() + ": " + item.value(),
                        new Source(SourceKind.approved, null, null, null), 0, null, null, null);
                candidates.put(ref, new ApprovedCandidate(candidate, "승인본 > " + item.title()));
            }

            // 비교용 자료값은 공개 답변의 근거가 아니다.
            var chunkIds = items.stream().flatMap(item -> item.citations().stream())
                    .filter(citation -> citation.target() == Target.CONTENT && citation.kind() == Kind.MATERIAL)
                    .map(citation -> positiveId(citation.sourceId())).filter(Objects::nonNull).distinct().toList();
            if (!chunkIds.isEmpty()) {
                for (var chunk : repository.findChunks(companyId, handoverId, chunkIds)) {
                    var candidate = materialCandidate(chunk, 0);
                    candidates.put(candidate.evidence(), new ApprovedCandidate(candidate,
                            chunk.getFileName() + " > " + chunk.getLocation()));
                }
            }
            return candidates;
        } catch (DataAccessException | Neo4jException e) {
            throw new BusinessException(ErrorCode.EVIDENCE_STORE_UNAVAILABLE);
        }
    }

    public static Candidate materialCandidate(ChunkRow chunk, double score) {
        return new Candidate(new EvidenceRef(EvidenceKind.chunk, chunk.getId().toString()),
                chunk.getContent(), new Source(SourceKind.material, chunk.getFileName(), chunk.getLocation(),
                chunk.getFileDate()), score, chunk.getDocId(), chunk.getStartChar(), chunk.getEndChar());
    }

    public static Long positiveId(String text) {
        if (text == null || !text.matches("[1-9][0-9]{0,18}")) return null;
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
