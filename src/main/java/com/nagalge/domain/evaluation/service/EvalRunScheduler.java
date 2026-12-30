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

/** 진행 중인 평가를 하나씩 실행한다 (JOB-10). 오래 걸려도 다른 예약 작업이 밀리지 않게 따로 만든 스레드에서 돈다 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvalRunScheduler {
    private final EvalRunJob evalRunJob;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("eval-run").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.eval.interval:5000}",
            fixedDelayString = "${nagalge.eval.interval:5000}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(this::runAll);
    }

    private void runAll() {
        try {
            while (!Thread.currentThread().isInterrupted() && evalRunJob.runOnce()) {
                // 잡을 수 있는 실행이 없을 때까지 이어서 처리한다
            }
        } catch (RuntimeException e) {
            log.error("평가 실행을 가져오지 못했어요: {}", e.getClass().getName());
        } finally {
            running.set(false);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("평가 실행을 끝내기 전에 서버를 꺼요.");
    }
}
