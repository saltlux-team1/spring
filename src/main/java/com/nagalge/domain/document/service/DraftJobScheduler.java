package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.service.DraftJobWorker.DraftRun;
import com.nagalge.domain.document.service.DraftResultService.RejectedDraftResult;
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

/** AI 응답을 기다리는 동안 다른 예약 작업이 밀리지 않게 전용 스레드에서 실행한다. */
@Slf4j
@Component
@ConditionalOnProperty(name = "nagalge.ai.draft-enabled", havingValue = "true")
public class DraftJobScheduler {
    private final DraftJobWorker worker;
    private final DraftResultService results;
    private final DraftJobRepository jobs;
    private final Duration leaseDuration;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("draft-job").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    public DraftJobScheduler(DraftJobWorker worker, DraftResultService results, DraftJobRepository jobs,
                             @Value("${nagalge.ai.draft-lease-duration:2m}") Duration leaseDuration,
                             @Value("${nagalge.ai.draft-read-timeout:60s}") Duration readTimeout) {
        if (leaseDuration.compareTo(readTimeout.plusSeconds(3)) <= 0) {
            throw new IllegalArgumentException("초안작성작업의 실행권 유효 시간을 확인해 주세요.");
        }
        this.worker = worker;
        this.results = results;
        this.jobs = jobs;
        this.leaseDuration = leaseDuration;
    }

    /** 앞 작업이 아직 돌고 있으면 넘어가고, 아니면 한 건을 전용 스레드에 맡기고 바로 돌아간다. */
    @Scheduled(fixedDelayString = "${nagalge.ai.draft-poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                worker.runNext(leaseDuration).ifPresent(this::save);
            } catch (RuntimeException ex) {
                log.error("초안작성작업을 처리하지 못했어요.", ex);
            } finally {
                running.set(false);
            }
        });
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

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("초안작성작업이 끝나기 전에 서버를 꺼요.");
    }
}
