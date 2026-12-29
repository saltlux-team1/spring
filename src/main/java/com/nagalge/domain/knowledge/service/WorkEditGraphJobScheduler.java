package com.nagalge.domain.knowledge.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Conditional;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** JOB-05 최신본과 작업본 반영을 전용 스레드에서 실행한다. */
@Slf4j
@Component
@RequiredArgsConstructor
@Conditional(GraphCaseCleanup.ConfiguredNeo4j.class)
public class WorkEditGraphJobScheduler {
    private final WorkEditGraphJobWorker workEditGraphJobWorker;
    private final DraftGraphJobWorker draftGraphJobWorker;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("work-edit-graph").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.graph.work-edit-poll-interval:5s}",
            fixedDelayString = "${nagalge.graph.work-edit-poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    boolean confirmed = draftGraphJobWorker.runNext();
                    boolean edited = workEditGraphJobWorker.runNext();
                    if (!confirmed && !edited) return;
                }
            } catch (RuntimeException e) {
                log.warn("그래프 반영 작업을 실행하지 못했어요: {}", e.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        });
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("그래프 반영 작업이 끝나기 전에 서버를 꺼요.");
    }
}
