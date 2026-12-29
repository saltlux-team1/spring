package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.knowledge.dto.DraftGraphRound;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.repository.DraftGraphJobRepository;
import com.nagalge.domain.knowledge.repository.DraftGraphJobRepository.DraftGraphJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** JOB-05 최신본 반영을 실행하고 성공한 회차만 JOB-06에 등록한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class DraftGraphJobWorker {
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));
    private static final String GRAPH_UPDATE_FAILED = "GRAPH_UPDATE_FAILED";
    private static final String GRAPH_STORE_UNAVAILABLE = "GRAPH_STORE_UNAVAILABLE";

    private final DraftGraphJobRepository draftGraphJobRepository;
    private final GraphDraftUpdateService graphDraftUpdateService;
    private final DraftJobRepository draftJobRepository;
    private final ObjectMapper objectMapper;

    /** 최신본 확정이 끝난 회차의 입력을 저장한다. 이전 작업을 다시 실행할 때도 같은 회차 키를 사용한다. */
    public boolean enqueue(long companyId, long handoverId, UUID roundKey, DraftGraphRound round) {
        return draftGraphJobRepository.enqueue(companyId, handoverId, Objects.requireNonNull(roundKey),
                objectMapper.valueToTree(Objects.requireNonNull(round)));
    }

    @Transactional
    public boolean runNext() {
        var next = draftGraphJobRepository.startNext();
        next.ifPresent(this::publishDraftJob);
        return next.isPresent();
    }

    private void publishDraftJob(DraftGraphJob job) {
        if (!job.drafting()) {
            draftGraphJobRepository.markFailed(job.id(), GRAPH_UPDATE_FAILED);
            return;
        }

        DraftGraphRound round;
        try {
            round = objectMapper.readValue(job.payload(), DraftGraphRound.class);
            var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
            if (!graphDraftUpdateService.confirmLatestRound(scope, round.confirmations())) {
                draftGraphJobRepository.markFailed(job.id(), GRAPH_UPDATE_FAILED);
                return;
            }
        } catch (Neo4jException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            retryGraphUpdate(job);
            return;
        } catch (JacksonException | IllegalArgumentException | IllegalStateException e) {
            draftGraphJobRepository.markFailed(job.id(), GRAPH_UPDATE_FAILED);
            return;
        }

        // Neo4j 커밋 이후에만 등록한다. PostgreSQL 완료 기록과 함께 커밋해 중간에 멈춰도 재실행할 수 있다.
        draftJobRepository.enqueue(job.companyId(), job.handoverId(), job.roundKey(),
                objectMapper.valueToTree(round.draft()));
        draftGraphJobRepository.markSucceeded(job.id());
    }

    private void retryGraphUpdate(DraftGraphJob job) {
        if (job.attempts() <= RETRY_DELAYS.size()) {
            draftGraphJobRepository.retryLater(job.id(), RETRY_DELAYS.get(job.attempts() - 1));
            return;
        }

        draftGraphJobRepository.markFailed(job.id(), GRAPH_STORE_UNAVAILABLE);
        log.warn("최신본 그래프 반영 실패. 작업 ID={}, 시도 횟수={}", job.id(), job.attempts());
    }
}
