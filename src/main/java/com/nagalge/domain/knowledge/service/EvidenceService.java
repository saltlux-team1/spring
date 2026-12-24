package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.EvidenceDto;
import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.repository.EvidenceRepository.*;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService.ApprovedCandidate;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.security.RunScope;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/* 근거 찾기 (IAPI-012). 베타봇은 승인본에 연결된 근거만 BM25로 검색한다. */
@Service
@Transactional(readOnly = true)
public class EvidenceService {

    private final EvidenceRepository evidenceRepository;
    private final HandoverRepository handoverRepository;
    private final Bm25Index bm25Index;
    private final ApprovedEvidenceService approvedEvidence;

    public EvidenceService(EvidenceRepository evidenceRepository,
                           HandoverRepository handoverRepository,
                           Bm25Index bm25Index, ApprovedEvidenceService approvedEvidence) {
        this.evidenceRepository = evidenceRepository;
        this.handoverRepository = handoverRepository;
        this.bm25Index = bm25Index;
        this.approvedEvidence = approvedEvidence;
    }

    /* 근거 찾기 */
    public EvidenceDto.Response findEvidence(RunScope runScope, EvidenceDto.Request request) {

        EvidenceDto.Scope scope = request.scope();

        // 1. 이번 실행에 허용된 회사·건·실행 번호인지 확인
        String action = runScope.action();
        boolean approvedOnly = RunScope.FIND_APPROVED_EVIDENCE.equals(action);
        if ((!approvedOnly && !RunScope.FIND_EVIDENCE.equals(action))
                || !runScope.allows(action, scope.companyId(), scope.handoverId(), request.conversationId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }

        // 2. 건 확인. 지워졌거나 기한이 지났으면 종료로 본다
        Handover handover = handoverRepository.find(scope.handoverId());
        if (handover == null || !handover.active(OffsetDateTime.now())) {
            throw new BusinessException(ErrorCode.HANDOVER_UNAVAILABLE);
        }

        // 3. 요청한 회사와 건의 회사가 같은지 확인
        if (!handover.company.id().equals(scope.companyId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }

        // 4. 검색
        Long companyId = Long.valueOf(scope.companyId());
        Long handoverId = Long.valueOf(scope.handoverId());
        try {
            if (approvedOnly || runScope.runId().startsWith("run-beta-")) {
                Long documentId = ApprovedEvidenceService.positiveId(runScope.documentId());
                if (documentId == null) throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
                var candidates = approvedEvidence.find(companyId, handoverId, documentId).values().stream()
                        .map(ApprovedCandidate::candidate).toList();
                return new EvidenceDto.Response(bm25Index.searchApproved(candidates, request.queryText(),
                        request.limitOrDefault()));
            }
            return new EvidenceDto.Response(searchByBm25(companyId, handoverId, request));
        } catch (DataAccessException | UncheckedIOException e) {
            throw new BusinessException(ErrorCode.EVIDENCE_STORE_UNAVAILABLE);
        }
    }

    private List<EvidenceDto.Candidate> searchByBm25(Long companyId, Long handoverId, EvidenceDto.Request request) {
        List<Bm25Index.Hit> hits = bm25Index.search(companyId, handoverId, request.queryText(), request.limitOrDefault());
        if (hits.isEmpty()) {
            return List.of();
        }

        // 본문은 항상 DB 에서 읽는다. 지워졌거나 이 건이 아닌 조각은 여기서 빠진다
        Map<Long, ChunkRow> chunks = evidenceRepository
                .findChunks(companyId, handoverId, hits.stream().map(Bm25Index.Hit::chunkId).toList())
                .stream()
                .collect(Collectors.toMap(ChunkRow::getId, Function.identity()));
        return hits.stream()
                .filter(hit -> chunks.containsKey(hit.chunkId()))
                .map(hit -> ApprovedEvidenceService.materialCandidate(chunks.get(hit.chunkId()), hit.score()))
                .toList();
    }

    /* 지금은 쓰지 않는다. BM25 와 같이 쓸 수도 있어 남겨 둔다 */
    List<EvidenceDto.Candidate> searchByVector(Long companyId, Long handoverId, EvidenceDto.Request request) {
        return evidenceRepository
                .searchByVector(companyId, handoverId, toVectorLiteral(request.queryVector()), request.limitOrDefault())
                .stream()
                .map(hit -> ApprovedEvidenceService.materialCandidate(hit, hit.getScore()))
                .toList();
    }

    // pgvector 텍스트 형식 "[0.1,0.2,...]"
    private String toVectorLiteral(List<Float> vector) {
        return vector.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",", "[", "]"));
    }

}
