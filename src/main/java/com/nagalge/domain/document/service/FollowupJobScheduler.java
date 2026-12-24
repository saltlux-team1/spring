package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import com.nagalge.domain.document.service.FollowupResultService.RejectedFollowupResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupJobScheduler {
    private final FollowupJobWorker worker;
    private final FollowupResultService results;
    private final FollowupJobRepository jobs;
    private final Duration leaseDuration;

    public FollowupJobScheduler(FollowupJobWorker worker, FollowupResultService results, FollowupJobRepository jobs,
                                @Value("${nagalge.ai.followup-lease-duration:2m}") Duration leaseDuration,
                                @Value("${nagalge.ai.followup-read-timeout:60s}") Duration readTimeout) {
        // AI 응답을 기다리는 동안 실행권이 끝나면 결과를 저장할 수 없다. 3초는 연결 제한 시간이다.
        if (leaseDuration.compareTo(readTimeout.plusSeconds(3)) <= 0) {
            throw new IllegalArgumentException("보완질문작업의 실행권 유효 시간을 확인해 주세요.");
        }
        this.worker = worker;
        this.results = results;
        this.jobs = jobs;
        this.leaseDuration = leaseDuration;
    }

    /** 앞 작업이 끝나고 5초 뒤에 다음 작업 한 건을 처리한다. */
    @Scheduled(fixedDelayString = "${nagalge.ai.followup-poll-interval:5s}")
    public void runNext() {
        worker.runNext(leaseDuration).ifPresent(this::save);
    }

    private void save(FollowupRun run) {
        var job = run.job();
        try {
            results.save(run);
        } catch (RejectedFollowupResult ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), ex.getMessage(), false);
        } catch (TransientDataAccessException ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), "FOLLOWUP_RESULT_STORE_UNAVAILABLE", true);
        }
    }
}
