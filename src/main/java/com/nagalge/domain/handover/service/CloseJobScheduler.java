package com.nagalge.domain.handover.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 종료한 건을 하나씩 지운다 (JOB-09). 오래 걸려도 다른 예약 작업이 밀리지 않게 따로 만든 스레드에서 돈다 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.close.enabled", havingValue = "true", matchIfMissing = true)
public class CloseJobScheduler {
    private final CloseJobWorker closeJobWorker;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("case-close").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.close.poll-interval:5s}",
            fixedDelayString = "${nagalge.close.poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(this::runAll);
    }

    private void runAll() {
        try {
            while (!Thread.currentThread().isInterrupted() && closeJobWorker.runNext()) {
                // 지울 건이 없을 때까지 이어서 처리한다
            }
        } catch (RuntimeException e) {
            log.error("종료 작업을 처리하지 못했어요: {}", e.getClass().getName());
        } finally {
            running.set(false);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("종료 작업이 끝나기 전에 서버를 꺼요.");
    }
}
