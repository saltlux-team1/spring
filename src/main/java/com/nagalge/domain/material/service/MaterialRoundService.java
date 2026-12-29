package com.nagalge.domain.material.service;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.repository.AiCallRepository;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository;
import com.nagalge.domain.material.entity.HandoverMaterial;
import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.exception.StoppedException;
import com.nagalge.domain.material.repository.ChunkRepository;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.service.chunk.TextChunker.Chunk;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** JOB-02 자료 처리의 단계와 결과를 저장한다. 저장할 때마다 이 작업을 아직 맡고 있는지 확인한다 */
@Service
@Transactional
@RequiredArgsConstructor
public class MaterialRoundService {
    private final HandoverRepository handoverRepository;
    private final HandoverMaterialRepository handoverMaterialRepository;
    private final MaterialJobRepository materialJobRepository;
    private final LatestPickJobRepository latestPickJobRepository;
    private final ChunkRepository chunkRepository;
    private final AiCallRepository aiCallRepository;
    private final GraphPersistenceService graphPersistenceService;

    @Value("${nagalge.material.lease:3m}")
    private Duration lease;

    public void renew(MaterialJob job) {
        if (!materialJobRepository.renew(job, lease)) throw new StoppedException();
    }

    public void updateStatus(MaterialJob job, String status) {
        checkOwned(job);
        handoverMaterialRepository.updateStatus(job.materialId(), status, null);
    }

    // 자료마다 조각을 한 벌만 둔다
    public void saveChunks(MaterialJob job, List<Chunk> chunks) {
        checkOwned(job);

        for (Chunk chunk : chunks) {
            chunkRepository.upsert(
                    job.companyId(),
                    job.handoverId(),
                    job.materialId(),
                    chunk.no(),
                    chunk.content(),
                    chunk.location(),
                    chunk.start(),
                    chunk.end()
            );
        }
        chunkRepository.deleteAfter(job.materialId(), chunks.size());
    }

    public void saveAiCalls(MaterialJob job, List<AiCall> aiCalls) {
        checkOwned(job);
        aiCallRepository.save(job.companyId(), job.handoverId(), null, aiCalls, List.of());
    }

    public void saveEmbeddings(MaterialJob job, Map<Long, String> vectors) {
        checkOwned(job);
        vectors.forEach((chunkId, vector) -> chunkRepository.updateEmbedding(job.materialId(), chunkId, vector));
    }

    public void saveGraph(MaterialJob job, GraphExtractionRequest request, GraphExtractionResponse response,
                          MaterialSource material, List<AiCall> aiCalls) {
        // AI 호출이 끝난 뒤 현재 작업 소유권과 건 상태를 확인하고 그래프를 쓴다
        checkOwned(job);
        aiCallRepository.save(job.companyId(), job.handoverId(), null, aiCalls, List.of());

        var saved = graphPersistenceService.replaceMaterialDraft(request, response, material);
        if (!saved.rejectedFacts().isEmpty()) throw MaterialProcessException.invalidAiOutput();
    }

    // datedAt: 파일에 적힌 날짜. 없으면 null
    public void succeed(MaterialJob job, OffsetDateTime datedAt, boolean graphExtracted) {
        checkOwned(job);
        materialJobRepository.succeed(job, graphExtracted);
        handoverMaterialRepository.updateStatus(job.materialId(), HandoverMaterial.SUCCEEDED, null);
        // 원본을 지운 뒤에도 최신본을 고를 수 있게 파일 날짜를 남긴다
        if (datedAt != null) {
            handoverMaterialRepository.updateFileDatedAt(job.materialId(), datedAt);
        }
        settle(job.companyId(), job.handoverId());
    }

    public void retryLater(MaterialJob job, Duration delay) {
        checkOwned(job);
        materialJobRepository.retryLater(job, delay);
    }

    // 끝내 실패한 파일의 조각은 검색에 나오지 않게 지운다. 다른 파일의 결과와 이 파일의 원본은 남긴다
    public void fail(MaterialJob job, String failureCode) {
        checkOwned(job);
        materialJobRepository.fail(job, failureCode);
        handoverMaterialRepository.updateStatus(job.materialId(), HandoverMaterial.FAILED, failureCode);
        chunkRepository.deleteByMaterialId(job.materialId());
        settle(job.companyId(), job.handoverId());
    }

    // 회차의 일이 모두 끝났으면 건의 처리 상태를 바꾼다. 그래프 작업(JOB-03)도 끝날 때 부른다.
    // 처리 완료로 바뀌었으면 같은 트랜잭션에서 최신본 고르기(JOB-04)를 등록한다
    public void settle(long companyId, long handoverId) {
        handoverRepository.lockHandover(handoverId);
        boolean completed = materialJobRepository.settle(companyId, handoverId);
        if (completed) latestPickJobRepository.enqueue(companyId, handoverId);
    }

    // 건을 먼저 잠근 뒤 작업을 확인한다. 건 종료와 같은 순서라 서로 기다리지 않는다 (DEC-API-06)
    private void checkOwned(MaterialJob job) {
        handoverRepository.lockHandover(job.handoverId());
        renew(job);
    }
}
