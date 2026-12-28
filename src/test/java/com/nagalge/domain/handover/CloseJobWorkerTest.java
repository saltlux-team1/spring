package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.nagalge.domain.handover.repository.CloseJobRepository;
import com.nagalge.domain.handover.repository.CloseJobRepository.CloseJob;
import com.nagalge.domain.handover.service.*;

import org.junit.jupiter.api.*;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class CloseJobWorkerTest {
    private final CloseJobRepository jobs = mock();
    private final TraceDeletionClient traces = mock();
    private final CasePurge purge = mock();
    private final CloseJobWorker worker = new CloseJobWorker(jobs, traces, purge);

    private CloseJob claim(boolean tracesHandled, int attempts) {
        var job = new CloseJob(9, 17, 42, "declared", tracesHandled, attempts, UUID.randomUUID());
        ReflectionTestUtils.setField(worker, "lease", Duration.ofMinutes(5));
        when(jobs.claimNext(any())).thenReturn(Optional.of(job));
        when(jobs.finishTraces(any(), any(), any())).thenReturn(true);
        return job;
    }

    @Test
    @DisplayName("LangSmith 기록을 먼저 지운 뒤 건 데이터를 지운다")
    void deletesTracesFirst() {
        claim(false, 1);
        assertTrue(worker.runNext());
        var order = inOrder(traces, jobs, purge);
        order.verify(traces).delete("17", "42", "close-9-1");
        order.verify(jobs).finishTraces(any(), eq("deleted"), any());
        order.verify(purge).purge("17", "42", "declared");
    }

    @Test
    @DisplayName("다른 서버가 이어받았으면 데이터를 지우지 않는다")
    void stopsWhenLeaseIsLost() {
        claim(false, 1);
        when(jobs.finishTraces(any(), any(), any())).thenReturn(false);
        worker.runNext();
        verifyNoInteractions(purge);
    }

    @Test
    @DisplayName("그래프 저장소 오류를 구분해 다시 시도한다")
    void marksGraphFailure() {
        var job = claim(true, 7);
        doThrow(new IllegalStateException(new ServiceUnavailableException("down"))).when(purge).purge(any(), any(), any());
        worker.runNext();
        verify(jobs).retryLater(job, Duration.ofMinutes(10), "GRAPH_STORE_UNAVAILABLE");
        verifyNoInteractions(traces);
    }

    @Test
    @DisplayName("서버를 끄는 중이면 시도 횟수를 쓰지 않고 돌려놓는다")
    void releasesWhenInterrupted() {
        var job = claim(false, MAX);
        when(traces.delete(any(), any(), any())).thenAnswer(i -> {
            Thread.currentThread().interrupt();
            throw new TraceDeletionException("AI_UNAVAILABLE", true, null);
        });
        worker.runNext();
        assertTrue(Thread.interrupted());   // 중단 표시는 그대로 둔다. 확인하면서 지운다
        verify(jobs).release(job);
        verify(jobs, never()).retryLater(any(), any(), any());
        verifyNoInteractions(purge);
    }

    private static final int MAX = 3;

    @Test
    @DisplayName("오류가 나도 다음 회차에 다시 실행한다")
    void schedulerSurvivesFailure() throws Exception {
        CloseJobWorker failing = mock();
        var done = new CountDownLatch(1);
        when(failing.runNext()).thenThrow(new IllegalStateException()).thenReturn(true).thenAnswer(i -> {
            done.countDown();
            return false;
        });
        var scheduler = new CloseJobScheduler(failing);
        try {
            for (int i = 0; i < 100 && done.getCount() > 0; i++) {
                scheduler.tick();
                done.await(20, TimeUnit.MILLISECONDS);
            }
            assertEquals(0, done.getCount());
        } finally {
            ReflectionTestUtils.invokeMethod(scheduler, "stop");
        }
    }

    @Configuration
    @EnableScheduling
    static class Scheduling {}

    @Test
    @DisplayName("따로 켜지 않아도 돌고, 끄면 돌지 않는다")
    void schedulerRunsByDefault() {
        CloseJobWorker polled = mock();
        var context = new ApplicationContextRunner().withUserConfiguration(Scheduling.class, CloseJobScheduler.class)
                // 실제 앱처럼 '5m' 같은 값을 시간으로 읽는다
                .withInitializer(c -> c.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withBean(CloseJobWorker.class, () -> polled)
                .withPropertyValues("nagalge.close.poll-interval=50ms");
        context.withPropertyValues("nagalge.close.enabled=false")
                .run(c -> assertEquals(0, c.getBeansOfType(CloseJobScheduler.class).size()));
        context.run(c -> verify(polled, timeout(5000).atLeast(2)).runNext());
    }
}
