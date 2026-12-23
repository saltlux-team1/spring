package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.service.DraftJobWorker.DraftRun;
import com.nagalge.domain.document.service.DraftResultService.RejectedDraftResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConditionalOnProperty(name = {"nagalge.ai.base-url", "nagalge.ai.draft-run-scope"})
public class DraftJobScheduler {
    private final DraftJobWorker worker;
    private final DraftResultService results;
    private final DraftJobRepository jobs;
    private final Duration leaseDuration;
    private final String runScope;

    public DraftJobScheduler(DraftJobWorker worker, DraftResultService results, DraftJobRepository jobs,
                             @Value("${nagalge.ai.draft-lease-duration:2m}") Duration leaseDuration,
                             @Value("${nagalge.ai.draft-read-timeout:60s}") Duration readTimeout,
                             @Value("${nagalge.ai.draft-run-scope}") String runScope) {
        if (runScope.isBlank() || leaseDuration.compareTo(readTimeout.plusSeconds(3)) <= 0) {
            throw new IllegalArgumentException("초안작성작업의 실행 범위와 실행권 유효 시간을 확인해 주세요.");
        }
        this.worker = worker;
        this.results = results;
        this.jobs = jobs;
        this.leaseDuration = leaseDuration;
        this.runScope = runScope;
    }

    @Scheduled(fixedDelayString = "${nagalge.ai.draft-poll-interval:5s}")
    public void runNext() {
        worker.runNext(leaseDuration, job -> runScope).ifPresent(this::save);
    }

    private void save(DraftRun run) {
        var job = run.job();
        try {
            results.save(run);
        } catch (RejectedDraftResult ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), ex.getMessage(), false);
        } catch (TransientDataAccessException ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), "DRAFT_RESULT_STORE_UNAVAILABLE", true);
        }
    }
}
