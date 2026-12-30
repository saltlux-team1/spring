package com.nagalge.domain.evaluation.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 평가(JOB-10)와 기록 재시도(JOB-11)가 다른 예약 작업이 함께 쓰는 스레드를 잡지 않는지 확인한다 */
@Timeout(10)
class EvalSchedulersTest {
    private final EvalRunJob evalRunJob = mock(EvalRunJob.class);
    private final EvalRecordRetryJob evalRecordRetryJob = mock(EvalRecordRetryJob.class);
    private final EvalRunScheduler evalRunScheduler = new EvalRunScheduler(evalRunJob);
    private final EvalRecordRetryScheduler evalRecordRetryScheduler = new EvalRecordRetryScheduler(evalRecordRetryJob);

    @AfterEach
    void stop() throws InterruptedException {
        evalRunScheduler.stop();
        evalRecordRetryScheduler.stop();
    }

    @Test
    @DisplayName("평가가 도는 동안 바로 돌아오고, 겹쳐 실행하지 않는다")
    void evalRunDoesNotBlock() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(evalRunJob.runOnce()).thenAnswer(call -> block(started, finish));

        checkDoesNotBlock(evalRunScheduler::tick, evalRunJob, started, finish);
    }

    @Test
    @DisplayName("기록을 다시 시도하는 동안 바로 돌아오고, 겹쳐 실행하지 않는다")
    void recordRetryDoesNotBlock() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(evalRecordRetryJob.runOnce()).thenAnswer(call -> block(started, finish));

        checkDoesNotBlock(evalRecordRetryScheduler::tick, evalRecordRetryJob, started, finish);
    }

    @Test
    @DisplayName("평가가 도는 동안에도 기록 재시도는 따로 돈다")
    void recordRetryRunsDuringEvaluation() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(evalRunJob.runOnce()).thenAnswer(call -> block(started, finish));

        evalRunScheduler.tick();
        started.await();
        evalRecordRetryScheduler.tick();

        verify(evalRecordRetryJob, timeout(3000)).runOnce();
        finish.countDown();
    }

    @Test
    @DisplayName("잡을 실행이 없을 때까지 이어서 처리하고, 오류가 나도 다음에 다시 돈다")
    void continuesAndRecovers() throws Exception {
        when(evalRunJob.runOnce()).thenReturn(true, true).thenThrow(new IllegalStateException("db")).thenReturn(false);

        evalRunScheduler.tick();
        verify(evalRunJob, timeout(3000).times(3)).runOnce();

        tickUntilRun(evalRunScheduler::tick, evalRunJob, 4);
    }

    @Test
    @DisplayName("서버를 끄면 실행 중인 평가를 중단하고 다음 실행을 잡지 않는다")
    void stopsRunningEvaluation() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        when(evalRunJob.runOnce()).thenAnswer(call -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted.countDown();
            }
            return true;
        });

        evalRunScheduler.tick();
        started.await();
        evalRunScheduler.stop();

        assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
        verify(evalRunJob, times(1)).runOnce();
    }

    private static boolean block(CountDownLatch started, CountDownLatch finish) throws InterruptedException {
        started.countDown();
        finish.await();
        return false;
    }

    // 전용 스레드로 넘기지 않으면 첫 tick에서 돌아오지 못한다
    private static void checkDoesNotBlock(Runnable tick, Object job, CountDownLatch started, CountDownLatch finish)
            throws InterruptedException {
        tick.run();
        started.await();
        tick.run();
        tick.run();
        Thread.sleep(200);
        assertThat(mockingDetails(job).getInvocations()).hasSize(1);

        finish.countDown();
        tickUntilRun(tick, job, 2);
    }

    // 앞 작업이 끝난 뒤 다음 tick에서 다시 도는지 확인한다
    private static void tickUntilRun(Runnable tick, Object job, int times) throws InterruptedException {
        while (mockingDetails(job).getInvocations().size() < times) {
            tick.run();
            Thread.sleep(20);
        }
    }
}
