package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.EvalAiDto.AiCall;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.repository.EvalAiCallRepository;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.evaluation.repository.EvalRunRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * JOB-10·JOB-11 의 DB 쓰기. 메서드마다 짧은 트랜잭션이고, AI 서버 호출은 이 밖에서 한다.
 * 쓰기 전에 실행 행을 잠그고 실행권(lease)이 아직 내 것인지 확인한다. 아니면 {@link LeaseLost}.
 */
@Service
@Transactional
public class EvalRunStore {
    private final Sessions sessions;
    private final EvalRunRepository evalRunRepository;
    private final EvalResultRepository evalResultRepository;
    private final EvalAiCallRepository evalAiCallRepository;

    public EvalRunStore(
            Sessions sessions,
            EvalRunRepository evalRunRepository,
            EvalResultRepository evalResultRepository,
            EvalAiCallRepository evalAiCallRepository
    ) {
        this.sessions = sessions;
        this.evalRunRepository = evalRunRepository;
        this.evalResultRepository = evalResultRepository;
        this.evalAiCallRepository = evalAiCallRepository;
    }

    /** 실행권을 다른 작업자가 가져갔거나 실행이 이미 끝남 */
    public static class LeaseLost extends RuntimeException {
        LeaseLost(long runId) {
            super("eval run " + runId + " 실행권 없음");
        }
    }

    /** 실행권과 평가 전용 회사·건 */
    public record Claim(
            long runId,
            UUID lease,
            long companyId,
            long handoverId
    ) {}

    /** JOB-10: 진행 중인 실행 하나를 잡는다 */
    public Optional<Claim> claimRun(Duration leaseTime) {
        UUID lease = UUID.randomUUID();
        OffsetDateTime now = sessions.now();

        return evalRunRepository.claimRun(lease, now, now.plus(leaseTime)).map(runId -> toClaim(runId, lease));
    }

    /** JOB-11: 접수된 기록 재시도 하나를 잡는다 */
    public Optional<Claim> claimRecordRetry(Duration leaseTime) {
        UUID lease = UUID.randomUUID();
        OffsetDateTime now = sessions.now();

        return evalRunRepository.claimRecordRetry(lease, now, now.plus(leaseTime)).map(runId -> toClaim(runId, lease));
    }

    private Claim toClaim(long runId, UUID lease) {
        long handoverId = evalRunRepository.findById(runId).orElseThrow().getHandoverId();

        return new Claim(runId, lease, evalRunRepository.findCompanyId(handoverId), handoverId);
    }

    private EvalRun lockHeldRun(Claim claim, Duration leaseTime) {
        EvalRun run = evalRunRepository.lockById(claim.runId())
                .filter(locked -> locked.heldBy(claim.lease()))
                .orElseThrow(() -> new LeaseLost(claim.runId()));
        run.extendLease(sessions.now().plus(leaseTime));
        return run;
    }

    /** 실행권을 늘리고 다음 대기 문항을 준다 */
    public Optional<EvalResult> findNextPending(Claim claim, Duration leaseTime) {
        lockHeldRun(claim, leaseTime);
        return evalResultRepository.findFirstByRunIdAndResultOrderByIdAsc(claim.runId(), EvalResult.PENDING);
    }

    public void saveGraded(
            Claim claim,
            Duration leaseTime,
            long resultId,
            String answer,
            String evidence,
            String factJudgements,
            int score,
            List<AiCall> calls
    ) {
        lockHeldRun(claim, leaseTime);
        EvalResult result = evalResultRepository.findById(resultId).orElseThrow();
        if (!result.isPending()) return;
        result.markGraded(answer, evidence, factJudgements, score, sumCost(calls));
        evalAiCallRepository.saveAll(claim.companyId(), claim.handoverId(), calls);
    }

    public void saveError(
            Claim claim,
            Duration leaseTime,
            long resultId,
            String answer,
            String evidence,
            List<AiCall> calls
    ) {
        lockHeldRun(claim, leaseTime);
        EvalResult result = evalResultRepository.findById(resultId).orElseThrow();
        if (!result.isPending()) return;
        result.markError(answer, evidence, sumCost(calls));
        evalAiCallRepository.saveAll(claim.companyId(), claim.handoverId(), calls);
    }

    public void fail(Claim claim, Duration leaseTime, String code) {
        lockHeldRun(claim, leaseTime).fail(code, sessions.now());
    }

    /** 외부 기록 UUID (처음 한 번 정해 저장) */
    public UUID recordId(Claim claim, Duration leaseTime) {
        return lockHeldRun(claim, leaseTime).assignRecordId();
    }

    public void complete(Claim claim, Duration leaseTime, String url) {
        lockHeldRun(claim, leaseTime).complete(url, sessions.now());
    }

    public void recordFailed(Claim claim, Duration leaseTime, String code) {
        lockHeldRun(claim, leaseTime).recordFailed(code, sessions.now());
    }

    private EvalRun lockHeldRecordRetry(Claim claim, Duration leaseTime) {
        EvalRun run = evalRunRepository.lockById(claim.runId())
                .filter(locked -> locked.heldForRecordBy(claim.lease()))
                .orElseThrow(() -> new LeaseLost(claim.runId()));
        run.extendLease(sessions.now().plus(leaseTime));
        return run;
    }

    /** JOB-11: 실행권을 늘리고 처음 기록 때 저장한 외부 기록 UUID 를 준다 */
    public UUID retryRecordId(Claim claim, Duration leaseTime) {
        return lockHeldRecordRetry(claim, leaseTime).assignRecordId();
    }

    public void recordRetried(Claim claim, Duration leaseTime, String url) {
        lockHeldRecordRetry(claim, leaseTime).recordRetried(url);
    }

    public void recordRetryFailed(Claim claim, Duration leaseTime, String code) {
        lockHeldRecordRetry(claim, leaseTime).recordRetryFailed(code);
    }

    @Transactional(readOnly = true)
    public EvalRun getRun(long runId) {
        return evalRunRepository.findById(runId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<EvalResult> listResults(long runId) {
        return evalResultRepository.findByRunIdOrderByIdAsc(runId);
    }

    private static BigDecimal sumCost(List<AiCall> calls) {
        return calls.stream()
                .map(AiCall::costUsd)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
