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

/** JOB-03 그래프 정리를 전용 스레드에서 실행한다. */
@Slf4j
@Component
@RequiredArgsConstructor
@Conditional(GraphCaseCleanup.ConfiguredNeo4j.class)
public class GraphRebuildJobScheduler {
    private final GraphRebuildJobWorker graphRebuildJobWorker;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("graph-rebuild").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(initialDelayString = "${nagalge.graph.rebuild-poll-interval:5s}",
            fixedDelayString = "${nagalge.graph.rebuild-poll-interval:5s}")
    public void tick() {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()
                        && (graphRebuildJobWorker.runNext() || graphRebuildJobWorker.settleNextStalledHandover())) {
                    // 등록된 작업을 건마다 따로 커밋한다.
                }
            } catch (RuntimeException e) {
                log.warn("그래프 정리 작업을 실행하지 못했어요: {}", e.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        });
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.warn("그래프 정리가 끝나기 전에 서버를 꺼요.");
    }
}
