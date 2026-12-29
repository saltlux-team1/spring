package com.nagalge.domain.material.service;

import com.nagalge.domain.material.service.storage.OriginalCleaner;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 기다리는 자료를 하나씩 처리한다. 오래 걸려도 다른 예약 작업이 밀리지 않게 따로 만든 스레드에서 돈다 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.material.enabled")
public class MaterialProcessScheduler {
    private final MaterialProcessWorker materialProcessWorker;
    private final OriginalCleaner originalCleaner;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("material-process").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.material.poll-interval:5s}",
            fixedDelayString = "${nagalge.material.poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                while (!Thread.currentThread().isInterrupted() && materialProcessWorker.runNext()) {
                    // 기다리는 자료가 없을 때까지 이어서 처리한다
                }
                originalCleaner.cleanLeft();
                originalCleaner.cleanDeleted();
            } catch (RuntimeException e) {
                log.error("자료 처리 작업을 가져오지 못했어요: {}", e.getClass().getName());
            } finally {
                running.set(false);
            }
        });
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            log.warn("자료 처리가 끝나기 전에 서버를 꺼요.");
        }
    }
}
