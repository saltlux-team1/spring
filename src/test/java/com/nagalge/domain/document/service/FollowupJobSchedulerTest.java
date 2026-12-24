package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupResponse;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import com.nagalge.domain.document.service.FollowupResultService.RejectedFollowupResult;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class FollowupJobSchedulerTest {
    private static final Duration LEASE = Duration.ofMinutes(2);

    private final FollowupJobWorker worker = mock(FollowupJobWorker.class);
    private final FollowupResultService results = mock(FollowupResultService.class);
    private final FollowupJobRepository jobs = mock(FollowupJobRepository.class);
    private final FollowupRun run = new FollowupRun(
            new ClaimedFollowupJob(9, 17, 42, null, 1, UUID.randomUUID()), List.of(),
            new FollowupResponse("verification", List.of(), List.of(), List.of()));

    @Test
    void savesNothingWhenThereIsNoRun() {
        when(worker.runNext(LEASE)).thenReturn(Optional.empty());

        scheduler(Duration.ofSeconds(60)).runNext();

        verifyNoInteractions(results, jobs);
    }

    @Test
    void failsRejectedResultWithoutRetry() {
        when(worker.runNext(LEASE)).thenReturn(Optional.of(run));
        doThrow(new RejectedFollowupResult("FOLLOWUP_RESULT_STALE")).when(results).save(run);

        scheduler(Duration.ofSeconds(60)).runNext();

        verify(jobs).recordFailure(9, run.job().leaseToken(), "FOLLOWUP_RESULT_STALE", false);
    }

    @Test
    void retriesTemporaryStoreError() {
        when(worker.runNext(LEASE)).thenReturn(Optional.of(run));
        doThrow(new CannotAcquireLockException("lock")).when(results).save(run);

        scheduler(Duration.ofSeconds(60)).runNext();

        verify(jobs).recordFailure(9, run.job().leaseToken(), "FOLLOWUP_RESULT_STORE_UNAVAILABLE", true);
    }

    @Test
    void refusesLeaseShorterThanAiTimeout() {
        assertThrows(IllegalArgumentException.class, () -> scheduler(Duration.ofSeconds(117)));
    }

    private FollowupJobScheduler scheduler(Duration readTimeout) {
        return new FollowupJobScheduler(worker, results, jobs, LEASE, readTimeout);
    }
}
