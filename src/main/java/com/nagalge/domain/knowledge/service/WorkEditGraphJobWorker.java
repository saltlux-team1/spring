package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.document.entity.WorkItem;
import com.nagalge.domain.document.repository.WorkItemRepository;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.repository.WorkEditGraphJobRepository;
import com.nagalge.domain.knowledge.repository.WorkEditGraphJobRepository.WorkEditJob;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.WorkEdit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** JOB-05 작업본 수정 결과를 임시 그래프에 반영한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkEditGraphJobWorker {
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));
    private static final String GRAPH_STORE_UNAVAILABLE = "GRAPH_STORE_UNAVAILABLE";
    private static final String GRAPH_UPDATE_FAILED = "GRAPH_UPDATE_FAILED";

    private final WorkEditGraphJobRepository workEditGraphJobRepository;
    private final WorkItemRepository workItemRepository;
    private final GraphDraftUpdateService graphDraftUpdateService;
    private final GraphPersistenceService graphPersistenceService;

    @Transactional
    public boolean runNext() {
        // 건 잠금을 작업 내내 유지한다. 실행기가 멈추면 PG가 작업과 잠금을 함께 되돌린다.
        Optional<WorkEditJob> next = workEditGraphJobRepository.lockNextHandoverJob()
                .flatMap(workEditGraphJobRepository::start);
        next.ifPresent(this::apply);
        return next.isPresent();
    }

    private void apply(WorkEditJob job) {
        try {
            WorkItem workItem = workItemRepository.findByIdAndHandoverId(job.workItemId(), job.handoverId())
                    .orElse(null);
            // 이전 작업이 늦게 실행돼도 현재 값이나 비워진 출처를 되살리지 않는다.
            if (workItem != null && workItem.getLockVersion() == job.savedVersion() && workItem.getUpdatedBy() != null) {
                var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
                graphDraftUpdateService.applyWorkEdit(scope, new WorkEdit(
                        workItem.getQuestionId().toString(),
                        workItem.getId().toString(),
                        job.savedVersion(),
                        workItem.getUpdatedBy().toString(),
                        workItem.getContent(),
                        findComparison(scope, workItem)
                ));
            }
        } catch (Neo4jException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            recordFailure(job, GRAPH_STORE_UNAVAILABLE, retryAfter(job.attempts()));
            return;
        } catch (IllegalArgumentException | IllegalStateException e) {
            recordFailure(job, GRAPH_UPDATE_FAILED, null);
            return;
        }
        workEditGraphJobRepository.markSucceeded(job.id());
    }

    private String findComparison(Scope scope, WorkItem workItem) {
        if (workItem.getMaterialValue() == null) return null;

        List<String> sourceChunkIds = workItemRepository.findSourceChunkIds(
                workItem.getCompanyId(), workItem.getHandoverId(), workItem.getId());
        if (sourceChunkIds.isEmpty()) return null;

        return graphPersistenceService.findDraftComparison(
                scope, workItem.getQuestionId().toString(), workItem.getMaterialValue(), sourceChunkIds).orElse(null);
    }

    private Duration retryAfter(int attempts) {
        return attempts <= RETRY_DELAYS.size() ? RETRY_DELAYS.get(attempts - 1) : null;
    }

    private void recordFailure(WorkEditJob job, String code, Duration retryAfter) {
        workEditGraphJobRepository.recordFailure(job.id(), code, retryAfter);
        log.warn("작업본 그래프 반영 실패: jobId={}, code={}, attempts={}", job.id(), code, job.attempts());
    }
}
