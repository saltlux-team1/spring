package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.repository.GraphRebuildJobRepository;
import com.nagalge.domain.knowledge.repository.GraphRebuildJobRepository.GraphRebuildJob;
import com.nagalge.domain.material.service.MaterialRoundService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * JOB-03 삭제한 자료를 임시 그래프에서 지운다. 남은 자료는 다시 추출하지 않고 그대로 쓴다.
 * 작업은 두 가지다. 자료 한 건 정리(target이 자료)와, 회차의 파일 처리와 정리가 모두 성공한 뒤의 마무리 확인(target 없음).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphRebuildJobWorker {
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));
    private static final String GRAPH_STORE_UNAVAILABLE = "GRAPH_STORE_UNAVAILABLE";
    private static final String GRAPH_UPDATE_FAILED = "GRAPH_UPDATE_FAILED";

    private final GraphRebuildJobRepository graphRebuildJobRepository;
    private final GraphPersistenceService graphPersistenceService;
    private final MaterialRoundService materialRoundService;

    @Transactional
    public boolean runNext() {
        // 건 잠금을 작업 내내 유지한다. 그래프를 지운 직후 서버가 멈추면 PG만 되돌아가 같은 작업을 다시 하는데,
        // 이미 지운 자료를 또 지워도 결과가 같다.
        Optional<GraphRebuildJob> next = graphRebuildJobRepository.lockNextHandoverJob()
                .flatMap(graphRebuildJobRepository::start);
        next.ifPresent(this::run);
        return next.isPresent();
    }

    @Transactional
    public boolean settleNextStalledHandover() {
        var handover = graphRebuildJobRepository.lockNextStalledHandover();
        handover.ifPresent(stalled -> materialRoundService.settle(stalled.companyId(), stalled.handoverId()));
        return handover.isPresent();
    }

    private void run(GraphRebuildJob job) {
        try {
            if (removeDeletedMaterials(job)) {
                graphRebuildJobRepository.markSucceeded(job.id());
            } else {
                recordFailure(job, GRAPH_UPDATE_FAILED);
            }
        } catch (Neo4jException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            recordFailure(job, GRAPH_STORE_UNAVAILABLE);
        }
        materialRoundService.settle(job.companyId(), job.handoverId());
    }

    // 마무리 작업도 먼저 지운다. 정리한 뒤에 끝난 자료 처리가 지운 자료를 다시 넣었을 수 있다
    private boolean removeDeletedMaterials(GraphRebuildJob job) {
        var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
        List<String> materialIds = job.materialId() == null
                ? graphRebuildJobRepository.findDeletedMaterialIds(job)
                : List.of(job.materialId().toString());

        graphPersistenceService.deleteMaterialDrafts(scope, materialIds);
        return !graphPersistenceService.hasMaterialDrafts(scope, materialIds);
    }

    // 30초, 2분 뒤에 다시 해서 총 3회까지 시도한다
    private void recordFailure(GraphRebuildJob job, String code) {
        boolean again = job.attempts() <= RETRY_DELAYS.size();
        if (again) {
            graphRebuildJobRepository.retryLater(job.id(), RETRY_DELAYS.get(job.attempts() - 1));
        } else {
            graphRebuildJobRepository.markFailed(job.id(), code);
        }
        log.warn("삭제한 자료의 그래프 정리 실패: jobId={}, code={}, {}번째 시도, 다시 시도={}",
                job.id(), code, job.attempts(), again);
    }
}
