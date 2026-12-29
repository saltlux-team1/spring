package com.nagalge.domain.material.service;

import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.material.repository.ChunkRepository;
import com.nagalge.domain.material.repository.ChunkRepository.AiCall;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.material.service.TextChunker.Chunk;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// 자료 처리의 단계와 결과를 저장한다. 저장할 때마다 이 작업을 아직 맡고 있는지 확인한다
@Service
@Transactional
@RequiredArgsConstructor
public class MaterialRoundService {
    private final HandoverRepository cases;
    private final MaterialJobRepository jobs;
    private final ChunkRepository chunks;
    private final GraphPersistenceService graph;
    private final JdbcClient jdbc;

    @Value("${nagalge.material.lease:3m}")
    private Duration lease;

    // 건이 종료됐거나 다른 서버가 이어받아 더 처리하면 안 된다
    static class StoppedException extends RuntimeException {}

    // 건을 먼저 잠근 뒤 작업을 확인한다. 건 종료와 같은 순서라 서로 기다리지 않는다 (DEC-API-06)
    private void own(MaterialJob job) {
        cases.lockHandover(job.handoverId());
        renew(job);
    }

    public void renew(MaterialJob job) {
        if (!jobs.renew(job, lease)) throw new StoppedException();
    }

    public void stage(MaterialJob job, String status) {
        own(job);
        jobs.setStatus(job.materialId(), status, null);
    }

    public void saveChunks(MaterialJob job, List<Chunk> split) {
        own(job);
        chunks.replace(job.companyId(), job.handoverId(), job.materialId(), split);
    }

    public void saveAiCalls(MaterialJob job, List<AiCall> calls) {
        own(job);
        chunks.saveAiCalls(job.companyId(), job.handoverId(), UUID.randomUUID(), calls);
    }

    public void saveEmbeddings(MaterialJob job, Map<Long, String> vectors) {
        own(job);
        vectors.forEach((chunkId, vector) -> chunks.saveEmbedding(job.materialId(), chunkId, vector));
    }

    public void saveGraph(MaterialJob job, GraphExtractionRequest request, GraphExtractionResponse response,
                          MaterialSource material, List<AiCall> calls) {
        // AI 호출이 끝난 뒤 현재 작업 소유권과 건 상태를 확인하고 그래프를 쓴다.
        own(job);
        chunks.saveAiCalls(job.companyId(), job.handoverId(), UUID.randomUUID(), calls);
        if (!graph.replaceMaterialDraft(request, response, material).rejectedFacts().isEmpty()) {
            throw MaterialProcessException.invalidAiOutput();
        }
    }

    public void succeed(MaterialJob job, OffsetDateTime datedAt, boolean graphExtracted) {
        own(job);
        jobs.succeed(job, graphExtracted);
        jobs.setStatus(job.materialId(), "succeeded", null);
        // 원본을 지운 뒤에도 최신본을 고를 수 있게 파일 날짜를 남긴다
        if (datedAt != null)
            jdbc.sql("update handover_materials set file_dated_at = :datedAt where id = :id")
                    .param("datedAt", datedAt).param("id", job.materialId()).update();
        settle(job.companyId(), job.handoverId(), job.roundKey());
    }

    public void retryLater(MaterialJob job, Duration delay) {
        own(job);
        jobs.retryLater(job, delay);
    }

    // 끝내 실패한 파일의 조각은 검색에 나오지 않게 지운다. 다른 파일의 결과와 이 파일의 원본은 남긴다
    public void fail(MaterialJob job, String code) {
        own(job);
        jobs.fail(job, code);
        jobs.setStatus(job.materialId(), "failed", code);
        chunks.deleteAll(job.materialId());
        settle(job.companyId(), job.handoverId(), job.roundKey());
    }

    // 회차의 일이 모두 끝났으면 건의 처리 상태를 바꾼다. 그래프 작업(JOB-03)도 끝날 때 부른다.
    // 최신본 고르기(JOB-04) 등록은 여기서 하지 않는다.
    public void settle(long companyId, long handoverId, UUID roundKey) {
        cases.lockHandover(handoverId);
        jobs.settle(companyId, handoverId, roundKey);
    }
}
