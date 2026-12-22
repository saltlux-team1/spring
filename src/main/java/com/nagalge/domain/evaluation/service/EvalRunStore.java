package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.EvalAiDto.AiCall;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.evaluation.repository.EvalRunRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * JOB-10·JOB-11 의 DB 쓰기. 메서드마다 짧은 트랜잭션이고, AI 서버 호출은 이 밖에서 한다.
 * 쓰기 전에 실행 행을 잠그고 실행권(lease)이 아직 내 것인지 확인한다. 아니면 {@link LeaseLost}.
 */
@Service
@Transactional
public class EvalRunStore {
    private final Sessions sessions;
    private final EvalRunRepository runs;
    private final EvalResultRepository results;
    private final JdbcTemplate jdbc;

    public EvalRunStore(Sessions sessions, EvalRunRepository runs, EvalResultRepository results,
                        JdbcTemplate jdbc) {
        this.sessions = sessions;
        this.runs = runs;
        this.results = results;
        this.jdbc = jdbc;
    }

    /** 실행권을 다른 작업자가 가져갔거나 실행이 이미 끝남 */
    public static class LeaseLost extends RuntimeException {
        LeaseLost(long runId) {
            super("eval run " + runId + " 실행권 없음");
        }
    }

    /** 실행권과 평가 전용 회사·건 */
    public record Claim(long runId, UUID lease, long companyId, long handoverId) {}

    public Claim claim(Duration leaseTime) {
        UUID lease = UUID.randomUUID();
        var now = sessions.now();
        Long runId = runs.claim(lease, now, now.plus(leaseTime));
        if (runId == null) return null;
        EvalRun run = runs.findById(runId).orElseThrow();
        return new Claim(runId, lease, runs.companyOf(run.handoverId()), run.handoverId());
    }

    /** JOB-11: 접수된 기록 재시도 하나를 잡는다. 없으면 null */
    public Claim claimRecordRetry(Duration leaseTime) {
        UUID lease = UUID.randomUUID();
        var now = sessions.now();
        Long runId = runs.claimRecordRetry(lease, now, now.plus(leaseTime));
        if (runId == null) return null;
        EvalRun run = runs.findById(runId).orElseThrow();
        return new Claim(runId, lease, runs.companyOf(run.handoverId()), run.handoverId());
    }

    private EvalRun hold(Claim c, Duration leaseTime) {
        EvalRun run = runs.lockById(c.runId());
        if (run == null || !run.heldBy(c.lease())) throw new LeaseLost(c.runId());
        run.renew(sessions.now().plus(leaseTime));
        return run;
    }

    /** 실행권을 늘리고 다음 대기 문항을 준다. 없으면 null */
    public EvalResult nextPending(Claim c, Duration leaseTime) {
        hold(c, leaseTime);
        return results.findFirstByRunIdAndResultOrderByIdAsc(c.runId(), "pending");
    }

    public void saveGraded(Claim c, Duration leaseTime, long resultId, String answer, String evidence,
                           String factJudgements, int score, List<AiCall> calls) {
        hold(c, leaseTime);
        EvalResult row = results.findById(resultId).orElseThrow();
        if (!row.pending()) return;
        row.graded(answer, evidence, factJudgements, score, cost(calls));
        saveCalls(c, calls);
    }

    public void saveError(Claim c, Duration leaseTime, long resultId, String answer, String evidence,
                          List<AiCall> calls) {
        hold(c, leaseTime);
        EvalResult row = results.findById(resultId).orElseThrow();
        if (!row.pending()) return;
        row.failed(answer, evidence, cost(calls));
        saveCalls(c, calls);
    }

    public void fail(Claim c, Duration leaseTime, String code) {
        hold(c, leaseTime).fail(code, sessions.now());
    }

    /** 외부 기록 UUID (처음 한 번 정해 저장) */
    public UUID recordId(Claim c, Duration leaseTime) {
        return hold(c, leaseTime).recordId();
    }

    public void complete(Claim c, Duration leaseTime, String url) {
        hold(c, leaseTime).complete(url, sessions.now());
    }

    public void recordFailed(Claim c, Duration leaseTime, String code) {
        hold(c, leaseTime).recordFailed(code, sessions.now());
    }

    private EvalRun holdRecordRetry(Claim c, Duration leaseTime) {
        EvalRun run = runs.lockById(c.runId());
        if (run == null || !run.heldForRecordBy(c.lease())) throw new LeaseLost(c.runId());
        run.renew(sessions.now().plus(leaseTime));
        return run;
    }

    /** JOB-11: 실행권을 늘리고 처음 기록 때 저장한 외부 기록 UUID 를 준다 */
    public UUID retryRecordId(Claim c, Duration leaseTime) {
        return holdRecordRetry(c, leaseTime).recordId();
    }

    public void recordRetried(Claim c, Duration leaseTime, String url) {
        holdRecordRetry(c, leaseTime).recordRetried(url);
    }

    public void recordRetryFailed(Claim c, Duration leaseTime, String code) {
        holdRecordRetry(c, leaseTime).recordRetryFailed(code);
    }

    @Transactional(readOnly = true)
    public EvalRun run(long runId) {
        return runs.findById(runId).orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<EvalResult> rows(long runId) {
        return results.findByRunIdOrderByIdAsc(runId);
    }

    private static BigDecimal cost(List<AiCall> calls) {
        return calls.stream()
                .map(AiCall::costUsd)
                .filter(c -> c != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // 외부 모델 호출 기록 (TBL-030). 한 문항의 저장 한 번을 response_id 하나로 묶고, 호출 참조로 구분한다
    private void saveCalls(Claim c, List<AiCall> calls) {
        UUID response = UUID.randomUUID();
        for (AiCall call : calls) {
            jdbc.update("""
                    insert into ai_calls (company_id, handover_id, purpose, trace_id, response_id, call_ref, sent_at,
                        model, prompt_version, reasoning_setting, input_tokens, output_tokens, cache_read_tokens,
                        cache_write_tokens, first_token_ms, total_ms, result, stop_reason, cost_usd)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    on conflict (company_id, handover_id, response_id, call_ref) do nothing
                    """,
                    c.companyId(), c.handoverId(), call.purpose(), call.traceId(), response,
                    call.callRef(), Timestamp.from(call.sentAt().toInstant()), call.model(),
                    call.promptVersion() == null ? "none" : call.promptVersion(),
                    call.reasoningSetting() == null ? "none" : call.reasoningSetting(),
                    call.inputTokens(), call.outputTokens(), call.cacheReadTokens(), call.cacheWriteTokens(),
                    call.firstTokenMs(), call.totalMs(), call.result(), call.stopReason(),
                    call.costUsd() == null ? BigDecimal.ZERO : call.costUsd());
        }
    }
}
