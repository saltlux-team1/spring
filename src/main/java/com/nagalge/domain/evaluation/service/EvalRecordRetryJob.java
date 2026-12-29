package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.service.EvalAiClients.Recording;
import com.nagalge.domain.evaluation.service.EvalRunStore.Claim;
import com.nagalge.domain.evaluation.service.EvalRunStore.LeaseLost;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * JOB-11 평가 기록 다시 시도. API-056 이 접수한 기록 실패(record_failed) 실행을 잡아
 * 처음 기록 때와 같은 외부 기록 UUID·같은 결과로 IAPI-010 만 다시 부른다.
 *
 * - 답 생성·채점을 다시 하지 않고, 결과 행과 지표를 바꾸지 않는다.
 * - 성공하면 completed + LangSmith 주소, 끝내 실패하면 record_failed 를 유지하고 실패 코드만 바꾼다 (DEC-019 로그).
 * - 작업자가 멈추면 접수(record_retry_pending)는 남아 있으므로 실행권이 만료된 뒤 다음 작업자가 기록만 다시 한다.
 *   첫 기록 응답이 유실됐어도 AI 서버가 같은 UUID 기록을 찾아 주소만 돌려준다 (IAPI-010 멱등성).
 */
@Component
public class EvalRecordRetryJob {
    private static final Logger log = LoggerFactory.getLogger(EvalRecordRetryJob.class);

    private final EvalRunStore evalRunStore;
    private final Recording recording;
    private final EvalRecords evalRecords;
    private final Duration lease;
    private final int attempts;
    private final long retryWaitMs;

    public EvalRecordRetryJob(
            EvalRunStore evalRunStore,
            Recording recording,
            EvalRecords evalRecords,
            @Value("${nagalge.eval.lease-seconds:300}") long leaseSeconds,
            @Value("${nagalge.eval.record-attempts:2}") int attempts,
            @Value("${nagalge.eval.record-retry-wait-ms:1000}") long retryWaitMs
    ) {
        this.evalRunStore = evalRunStore;
        this.recording = recording;
        this.evalRecords = evalRecords;
        this.lease = Duration.ofSeconds(leaseSeconds);
        this.attempts = Math.max(1, attempts);
        this.retryWaitMs = retryWaitMs;
    }

    @Scheduled(fixedDelayString = "${nagalge.eval.record-retry-interval:${nagalge.eval.interval:5000}}",
            initialDelayString = "${nagalge.eval.record-retry-interval:${nagalge.eval.interval:5000}}")
    public void poll() {
        while (runOnce()) {
            // 잡을 수 있는 접수가 없을 때까지
        }
    }

    /** 접수된 기록 재시도 하나를 처리한다. 잡은 것이 없으면 false */
    public boolean runOnce() {
        Optional<Claim> claim = evalRunStore.claimRecordRetry(lease);
        claim.ifPresent(this::retrySafely);

        return claim.isPresent();
    }

    private void retrySafely(Claim claim) {
        try {
            retry(claim);
        } catch (LeaseLost e) {
            log.warn("평가 실행 {} 기록 재시도 실행권을 잃어 멈춤", claim.runId());
        } catch (RuntimeException e) {
            // 예상하지 못한 오류: 접수가 남아 있으므로 실행권이 만료되면 다시 한다
            log.error("평가 실행 {} 기록 재시도 중 오류", claim.runId(), e);
        }
    }

    private void retry(Claim claim) {
        Scope scope = new Scope(Long.toString(claim.companyId()), Long.toString(claim.handoverId()));
        UUID recordId = evalRunStore.retryRecordId(claim, lease);
        EvalRun run = evalRunStore.getRun(claim.runId());
        RecordRequest request = evalRecords.toRequest(scope, run, recordId, evalRunStore.listResults(claim.runId()));

        try {
            Recorded recorded = recordWithRetry(claim, request);
            evalRunStore.recordRetried(claim, lease, recorded.url());
            log.info("평가 실행 {} LangSmith 기록 재시도 성공", claim.runId());
        } catch (EvalAiException e) {
            evalRunStore.recordRetryFailed(claim, lease, e.code());
        }
    }

    /** IAPI-010 을 총 attempts 번까지 부른다. 다시 해도 안 되는 오류면 바로 던진다 */
    private Recorded recordWithRetry(Claim claim, RecordRequest request) {
        for (int attempt = 1; ; attempt++) {
            Call call = new Call(request.scope(), EvalRunJob.runScope(claim), UUID.randomUUID().toString());
            try {
                return recording.record(call, request);
            } catch (EvalAiException e) {
                if (e.fatal() || !e.retryable() || attempt >= attempts) {
                    log.error("평가 실행 {} LangSmith 기록 재시도 실패 ({}회): {}", claim.runId(), attempt,
                            e.getMessage());
                    throw e;
                }
                log.warn("평가 실행 {} LangSmith 기록 재시도 {}/{} 실패: {}", claim.runId(), attempt, attempts,
                        e.getMessage());
                RetryWait.sleep(retryWaitMs);
            }
        }
    }
}
