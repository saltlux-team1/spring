package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.EvidenceDto;
import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.repository.EvidenceRepository.*;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.security.RunScope;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/* 근거 찾기 (IAPI-012). BM25 로만 검색한다. */
/* TODO 지식 그래프 설계 후: 베타봇은 승인 리비전 노드가 가리키는 조각만 검색해야 한다. (KG-002).
    지금은 같은 건의 모든 조각을 검색하므로, 실제 베타봇 공개 전 범위 제한이 필요.
* */
@Service
@Transactional(readOnly = true)
public class EvidenceService {

    private final EvidenceRepository evidenceRepository;
    private final HandoverRepository handoverRepository;
    private final Bm25Index bm25Index;

    public EvidenceService(EvidenceRepository evidenceRepository,
                           HandoverRepository handoverRepository,
                           Bm25Index bm25Index) {
        this.evidenceRepository = evidenceRepository;
        this.handoverRepository = handoverRepository;
        this.bm25Index = bm25Index;
    }

    /* 근거 찾기 */
    public EvidenceDto.Response findEvidence(RunScope runScope, EvidenceDto.Request request) {

        EvidenceDto.Scope scope = request.scope();

        // 1. 이번 실행에 허용된 회사·건·실행 번호인지 확인
        if (!runScope.allows(RunScope.FIND_EVIDENCE, scope.companyId(), scope.handoverId(),
                request.conversationId())) {
            throw new BusinessException(ErrorCode.GRAPH_SCOPE_MISMATCH);
        }

        // 2. 건 확인. 종료된 건은 행이 지워지므로 없으면 종료로 본다
        Handover handover = handoverRepository.find(scope.handoverId());
        if (handover == null) {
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
                .map(hit -> toCandidate(chunks.get(hit.chunkId()), hit.score()))
                .toList();
    }

    /* 지금은 쓰지 않는다. BM25 와 같이 쓸 수도 있어 남겨 둔다 */
    List<EvidenceDto.Candidate> searchByVector(Long companyId, Long handoverId, EvidenceDto.Request request) {
        return evidenceRepository
                .searchByVector(companyId, handoverId, toVectorLiteral(request.queryVector()), request.limitOrDefault())
                .stream()
                .map(hit -> toCandidate(hit, hit.getScore()))
                .toList();
    }

    // pgvector 텍스트 형식 "[0.1,0.2,...]"
    private String toVectorLiteral(List<Float> vector) {
        return vector.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private EvidenceDto.Candidate toCandidate(ChunkRow hit, double score) {

        return new EvidenceDto.Candidate(
                new EvidenceDto.EvidenceRef(EvidenceDto.EvidenceKind.chunk, String.valueOf(hit.getId())),
                hit.getContent(),
                new EvidenceDto.Source(
                        EvidenceDto.SourceKind.material,
                        hit.getFileName(),
                        hit.getLocation(),
                        hit.getFileDate()),
                score,
                hit.getDocId(),
                hit.getStartChar(),
                hit.getEndChar());
    }
}
