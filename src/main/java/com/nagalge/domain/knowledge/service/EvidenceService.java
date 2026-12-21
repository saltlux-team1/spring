package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.EvidenceDto;
import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.repository.EvidenceRepository.*;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

/* 근거 찾기 (IAPI-012). 현재는 '벡터 검색만' 구현했다. */
/* TODO 지식 그래프 설계 후: 베타봇은 승인 리비전 노드가 가리키는 조각만 검색해야 한다. (KG-002).
    지금은 같은 건의 모든 조각을 검색하므로, 실제 베타봇 공개 전 범위 제한이 필요.
* */
@Service
@Transactional(readOnly = true)
public class EvidenceService {

    private final EvidenceRepository evidenceRepository;
    private final HandoverRepository handoverRepository;

    public EvidenceService(EvidenceRepository evidenceRepository,
                           HandoverRepository handoverRepository) {
        this.evidenceRepository = evidenceRepository;
        this.handoverRepository = handoverRepository;
    }

    /* 근거 찾기 */
    public EvidenceDto.Response findEvidence(EvidenceDto.Request request) {

        EvidenceDto.Scope scope = request.scope();

        // 1. 건 확인. 종료된 건은 행이 지워지므로 없으면 종료로 본다
        Handover handover = handoverRepository.find(scope.handoverId());
        if (handover == null) {
            throw new BusinessException(ErrorCode.HANDOVER_UNAVAILABLE);
        }

        // 2. 요청한 회사와 건의 회사가 같은지 확인
        if (!handover.company.id().equals(scope.companyId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }

        // 3. 벡터 검색
        List<EvidenceHit> hits;
        try {
            hits = evidenceRepository.searchByVector(
                    Long.valueOf(scope.companyId()),
                    Long.valueOf(scope.handoverId()),
                    toVectorLiteral(request.queryVector()),
                    request.limitOrDefault());
        } catch (DataAccessException e) {
            throw new BusinessException(ErrorCode.EVIDENCE_STORE_UNAVAILABLE);
        }

        // 4. 응답 변환
        List<EvidenceDto.Candidate> candidates = hits.stream()
                .map(this::toCandidate)
                .toList();

        return new EvidenceDto.Response(candidates);
    }

    // pgvector 텍스트 형식 "[0.1,0.2,...]"
    private String toVectorLiteral(List<Float> vector) {
        return vector.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private EvidenceDto.Candidate toCandidate(EvidenceHit hit) {

        return new EvidenceDto.Candidate(
                new EvidenceDto.EvidenceRef(EvidenceDto.EvidenceKind.chunk, String.valueOf(hit.getId())),
                hit.getContent(),
                new EvidenceDto.Source(
                        EvidenceDto.SourceKind.material,
                        hit.getFileName(),
                        hit.getLocation(),
                        hit.getFileDate()),
                hit.getScore(),
                hit.getDocId(),
                hit.getStartChar(),
                hit.getEndChar());
    }
}
