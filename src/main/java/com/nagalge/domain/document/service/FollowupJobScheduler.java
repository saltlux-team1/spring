package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import com.nagalge.domain.document.service.FollowupResultService.RejectedFollowupResult;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** JOB-07 보완질문작업 예약 실행. AI 응답을 기다리는 동안 다른 예약 작업이 밀리지 않게 전용 스레드에서 실행한다 */
@Slf4j
@Component
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupJobScheduler {

    private static final String STORE_UNAVAILABLE = "FOLLOWUP_RESULT_STORE_UNAVAILABLE";
    private static final int STOP_TIMEOUT_SECONDS = 10;

    private final FollowupJobWorker followupJobWorker;
    private final FollowupResultService followupResultService;
    private final FollowupJobRepository followupJobRepository;
    private final Duration leaseDuration;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("followup-job").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    public FollowupJobScheduler(
            FollowupJobWorker followupJobWorker,
            FollowupResultService followupResultService,
            FollowupJobRepository followupJobRepository,
            @Value("${nagalge.ai.followup-lease-duration:2m}") Duration leaseDuration,
            @Value("${nagalge.ai.followup-read-timeout:60s}") Duration readTimeout
    ) {
        // AI 응답을 기다리는 동안 실행권이 끝나면 결과를 저장할 수 없다
        if (leaseDuration.compareTo(readTimeout.plus(FollowupAiClient.CONNECT_TIMEOUT)) <= 0) {
            throw new IllegalArgumentException("보완질문작업의 실행권 유효 시간을 확인해 주세요.");
        }

        this.followupJobWorker = followupJobWorker;
        this.followupResultService = followupResultService;
        this.followupJobRepository = followupJobRepository;
        this.leaseDuration = leaseDuration;
    }

    /** 앞 작업이 아직 돌고 있으면 넘어가고, 아니면 한 건을 전용 스레드에 맡기고 바로 돌아간다 */
    @Scheduled(fixedDelayString = "${nagalge.ai.followup-poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(() -> {
            try {
                followupJobWorker.runNext(leaseDuration).ifPresent(this::save);
            } catch (RuntimeException e) {
                log.error("보완질문작업을 처리하지 못했어요.", e);
            } finally {
                running.set(false);
            }
        });
    }

    private void save(FollowupRun run) {
        ClaimedFollowupJob job = run.job();

        try {
            followupResultService.save(run);
        } catch (RejectedFollowupResult e) {
            followupJobRepository.recordFailure(job.id(), job.leaseToken(), e.getMessage(), false);
        } catch (TransientDataAccessException e) {
            followupJobRepository.recordFailure(job.id(), job.leaseToken(), STORE_UNAVAILABLE, true);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            log.warn("보완질문작업이 끝나기 전에 서버를 꺼요.");
        }
    }
}
