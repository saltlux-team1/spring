package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupResponse;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import com.nagalge.domain.document.service.FollowupResultService.RejectedFollowupResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.CannotAcquireLockException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@Timeout(10)
class FollowupJobSchedulerTest {
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final long WAIT = 3000;

    private final FollowupJobWorker worker = mock(FollowupJobWorker.class);
    private final FollowupResultService results = mock(FollowupResultService.class);
    private final FollowupJobRepository jobs = mock(FollowupJobRepository.class);
    private final FollowupRun run = new FollowupRun(
            new ClaimedFollowupJob(9, 17, 42, null, 1, UUID.randomUUID()), List.of(),
            new FollowupResponse("verification", List.of(), List.of(), List.of()));
    private final FollowupJobScheduler scheduler = scheduler(Duration.ofSeconds(60));

    @AfterEach
    void stop() throws InterruptedException {
        scheduler.stop();
    }

    @Test
    void returnsWhileAiIsStillAnsweringAndDoesNotOverlap() throws Exception {
        var started = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        when(worker.runNext(LEASE)).thenAnswer(call -> {
            started.countDown();
            answer.await();
            return Optional.empty();
        });

        scheduler.tick(); // 전용 스레드로 넘기지 않으면 여기서 돌아오지 못한다.
        started.await();
        scheduler.tick();
        scheduler.tick();
        verify(worker, after(200).times(1)).runNext(LEASE);

        answer.countDown();
        tickUntilRunTwice();
    }

    @Test
    void keepsRunningAfterUnexpectedError() throws Exception {
        when(worker.runNext(LEASE)).thenThrow(new IllegalStateException("db")).thenReturn(Optional.empty());

        scheduler.tick();

        tickUntilRunTwice();
    }

    @Test
    void failsRejectedResultWithoutRetry() {
        when(worker.runNext(LEASE)).thenReturn(Optional.of(run));
        doThrow(new RejectedFollowupResult("FOLLOWUP_RESULT_STALE")).when(results).save(run);

        scheduler.tick();

        verify(jobs, timeout(WAIT)).recordFailure(9, run.job().leaseToken(), "FOLLOWUP_RESULT_STALE", false);
    }

    @Test
    void retriesTemporaryStoreError() {
        when(worker.runNext(LEASE)).thenReturn(Optional.of(run));
        doThrow(new CannotAcquireLockException("lock")).when(results).save(run);

        scheduler.tick();

        verify(jobs, timeout(WAIT)).recordFailure(9, run.job().leaseToken(), "FOLLOWUP_RESULT_STORE_UNAVAILABLE", true);
    }

    @Test
    void refusesLeaseShorterThanAiTimeout() {
        assertThrows(IllegalArgumentException.class, () -> scheduler(Duration.ofSeconds(117)));
    }

    /** 앞 작업이 끝나면 다음 작업을 다시 시작하는지 확인한다. */
    private void tickUntilRunTwice() throws InterruptedException {
        while (mockingDetails(worker).getInvocations().size() < 2) {
            scheduler.tick();
            Thread.sleep(20);
        }
    }

    private FollowupJobScheduler scheduler(Duration readTimeout) {
        return new FollowupJobScheduler(worker, results, jobs, LEASE, readTimeout);
    }
}
