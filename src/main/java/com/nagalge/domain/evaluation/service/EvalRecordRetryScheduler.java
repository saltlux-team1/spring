package com.nagalge.domain.evaluation.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 접수된 평가 기록을 하나씩 다시 시도한다 (JOB-11). 오래 걸려도 다른 예약 작업이 밀리지 않게 따로 만든 스레드에서 돈다 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalRecordRetryScheduler {
    private final EvalRecordRetryJob evalRecordRetryJob;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("eval-record-retry").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.eval.record-retry-interval:${nagalge.eval.interval:5000}}",
            fixedDelayString = "${nagalge.eval.record-retry-interval:${nagalge.eval.interval:5000}}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(this::runAll);
    }

    private void runAll() {
        try {
            while (!Thread.currentThread().isInterrupted() && evalRecordRetryJob.runOnce()) {
                // 잡을 수 있는 접수가 없을 때까지 이어서 처리한다
            }
        } catch (RuntimeException e) {
            log.error("평가 기록 재시도를 가져오지 못했어요: {}", e.getClass().getName());
        } finally {
            running.set(false);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("평가 기록 재시도를 끝내기 전에 서버를 꺼요.");
    }
}
