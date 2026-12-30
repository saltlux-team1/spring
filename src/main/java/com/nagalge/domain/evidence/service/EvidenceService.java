package com.nagalge.domain.evidence.service;

import com.nagalge.domain.evidence.dto.EvidenceDto.*;
import com.nagalge.domain.evidence.repository.EvidenceRepository;
import com.nagalge.domain.evidence.repository.EvidenceRepository.*;
import com.nagalge.domain.evidence.service.Bm25Index.Hit;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService;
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

/** 근거 찾기 (IAPI-012). 베타봇은 승인본에 연결된 근거만 BM25로 검색한다. */
@Service
@Transactional(readOnly = true)
public class EvidenceService {
    private static final String BETA_RUN_PREFIX = "run-beta-";     // BetaAnswerClient 가 만드는 실행 번호의 앞부분

    private final EvidenceRepository evidenceRepository;
    private final HandoverRepository handoverRepository;
    private final Bm25Index bm25Index;
    private final ApprovedEvidenceService approvedEvidenceService;

    public EvidenceService(
            EvidenceRepository evidenceRepository,
            HandoverRepository handoverRepository,
            Bm25Index bm25Index,
            ApprovedEvidenceService approvedEvidenceService
    ) {
        this.evidenceRepository = evidenceRepository;
        this.handoverRepository = handoverRepository;
        this.bm25Index = bm25Index;
        this.approvedEvidenceService = approvedEvidenceService;
    }

    /** IAPI-012 근거 찾기 */
    public FoundEvidence findEvidence(RunScope runScope, FindEvidence request) {

        // 실행 범위를 건보다 먼저 확인한다. 허용되지 않은 건이 있는지 없는지를 알리지 않기 위해서다
        checkRunScope(runScope, request);
        checkHandover(request.scope());

        try {
            List<Candidate> candidates = isApprovedOnly(runScope)
                    ? searchApproved(runScope, request)
                    : searchMaterials(request);

            return new FoundEvidence(candidates);
        } catch (DataAccessException | UncheckedIOException e) {
            // AI 서버가 다시 시도할 수 있는 오류로 바꾼다
            throw new BusinessException(ErrorCode.EVIDENCE_STORE_UNAVAILABLE);
        }
    }

    /* 이번 실행에 허용된 작업·회사·건·실행 번호인지 확인 */
    private void checkRunScope(RunScope runScope, FindEvidence request) {
        String action = runScope.action();
        boolean searchAction = RunScope.FIND_EVIDENCE.equals(action) || RunScope.FIND_APPROVED_EVIDENCE.equals(action);
        Scope scope = request.scope();

        if (!searchAction
                || !runScope.allows(action, scope.companyId(), scope.handoverId(), request.conversationId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }
    }

    /* 지워졌거나 기한이 지난 건은 종료로 본다. 요청한 회사와 건의 회사도 같아야 한다 */
    private void checkHandover(Scope scope) {
        Handover handover = handoverRepository.find(scope.handoverId());

        if (handover == null || !handover.isActive(OffsetDateTime.now())) {
            throw new BusinessException(ErrorCode.HANDOVER_UNAVAILABLE);
        }
        if (!handover.company.id().equals(scope.companyId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }
    }

    /* 베타봇 실행이면 작업 이름과 관계없이 승인본 근거만 찾는다 */
    private boolean isApprovedOnly(RunScope runScope) {

        return RunScope.FIND_APPROVED_EVIDENCE.equals(runScope.action())
                || runScope.runId().startsWith(BETA_RUN_PREFIX);
    }

    /* 승인본에 연결된 근거만 BM25 로 찾는다 */
    private List<Candidate> searchApproved(RunScope runScope, FindEvidence request) {
        Long documentId = ApprovedEvidenceService.positiveId(runScope.documentId());
        if (documentId == null) throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);

        Long companyId = Long.valueOf(request.scope().companyId());
        Long handoverId = Long.valueOf(request.scope().handoverId());
        List<Candidate> candidates = approvedEvidenceService.find(companyId, handoverId, documentId).values().stream()
                .map(ApprovedCandidate::candidate)
                .toList();

        return bm25Index.searchApproved(candidates, request.queryText(), request.limitOrDefault());
    }

    /* 건의 자료 조각 전체에서 BM25 로 찾는다 */
    private List<Candidate> searchMaterials(FindEvidence request) {
        Long companyId = Long.valueOf(request.scope().companyId());
        Long handoverId = Long.valueOf(request.scope().handoverId());

        List<Hit> hits = bm25Index.search(companyId, handoverId, request.queryText(), request.limitOrDefault());
        if (hits.isEmpty()) return List.of();

        // 본문은 항상 DB 에서 읽는다. 지워졌거나 이 건이 아닌 조각은 여기서 빠진다
        List<Long> chunkIds = hits.stream().map(Hit::chunkId).toList();
        Map<Long, ChunkRow> chunks = evidenceRepository.findChunks(companyId, handoverId, chunkIds).stream()
                .collect(Collectors.toMap(ChunkRow::getId, Function.identity()));

        return hits.stream()
                .filter(hit -> chunks.containsKey(hit.chunkId()))
                .map(hit -> ApprovedEvidenceService.materialCandidate(chunks.get(hit.chunkId()), hit.score()))
                .toList();
    }

    /* 지금은 쓰지 않는다. BM25 와 같이 쓸 수도 있어 남겨 둔다 */
    List<Candidate> searchByVector(Long companyId, Long handoverId, FindEvidence request) {

        return evidenceRepository
                .searchByVector(companyId, handoverId, toVectorLiteral(request.queryVector()), request.limitOrDefault())
                .stream()
                .map(hit -> ApprovedEvidenceService.materialCandidate(hit, hit.getScore()))
                .toList();
    }

    /* pgvector 텍스트 형식 "[0.1,0.2,...]" */
    private String toVectorLiteral(List<Float> vector) {

        return vector.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",", "[", "]"));
    }
}
