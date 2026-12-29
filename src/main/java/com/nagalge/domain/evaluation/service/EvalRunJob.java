package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import com.nagalge.domain.evaluation.service.EvalRunStore.Claim;
import com.nagalge.domain.evaluation.service.EvalRunStore.LeaseLost;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.*;

/**
 * JOB-10 평가 실행. API-055 가 만든 진행 중(running) 실행을 잡아 대기 문항을 하나씩 처리한다.
 * 문항마다 IAPI-007(답 + 근거 검색) → IAPI-009(채점) → 결과 행 저장, 다 끝나면 IAPI-010(LangSmith 기록).
 *
 * - 문항 오류(재시도 뒤에도 실패)는 그 행만 error 로 두고 다음 문항으로 간다.
 * - 인증·설정·미연결처럼 문항을 바꿔도 같은 오류면 실행을 failed 로 끝낸다.
 * - 기록에만 실패하면 record_failed. 같은 외부 기록 UUID 로 API-056(JOB-11)이 다시 기록한다.
 * - 작업자가 멈추면 실행권이 만료된 뒤 다음 작업자가 남은 대기 문항부터 이어 간다.
 */
@Component
public class EvalRunJob {
    private static final Logger log = LoggerFactory.getLogger(EvalRunJob.class);

    // 답을 받지 못한 문항의 근거 칸 (빈 JSON 배열)
    private static final String NO_EVIDENCE = "[]";

    private final EvalRunStore evalRunStore;
    private final BetabotAnswers betabotAnswers;
    private final Grading grading;
    private final Recording recording;
    private final EvalRecords evalRecords;
    private final ObjectMapper objectMapper;
    private final Duration lease;
    private final int answerAttempts;
    private final long answerRetryWaitMs;

    public EvalRunJob(
            EvalRunStore evalRunStore,
            BetabotAnswers betabotAnswers,
            Grading grading,
            Recording recording,
            EvalRecords evalRecords,
            ObjectMapper objectMapper,
            @Value("${nagalge.eval.lease-seconds:300}") long leaseSeconds,
            @Value("${nagalge.eval.answer-attempts:2}") int answerAttempts,
            @Value("${nagalge.eval.answer-retry-wait-ms:1000}") long answerRetryWaitMs
    ) {
        this.evalRunStore = evalRunStore;
        this.betabotAnswers = betabotAnswers;
        this.grading = grading;
        this.recording = recording;
        this.evalRecords = evalRecords;
        this.objectMapper = objectMapper;
        this.lease = Duration.ofSeconds(leaseSeconds);
        this.answerAttempts = Math.max(1, answerAttempts);
        this.answerRetryWaitMs = answerRetryWaitMs;
    }

    @Scheduled(fixedDelayString = "${nagalge.eval.interval:5000}",
            initialDelayString = "${nagalge.eval.interval:5000}")
    public void poll() {
        while (runOnce()) {
            // 잡을 수 있는 실행이 없을 때까지
        }
    }

    /** 실행 하나를 잡아 끝까지(또는 실행권을 잃을 때까지) 처리한다. 잡은 실행이 없으면 false */
    public boolean runOnce() {
        Optional<Claim> claim = evalRunStore.claimRun(lease);
        claim.ifPresent(this::evaluateSafely);

        return claim.isPresent();
    }

    private void evaluateSafely(Claim claim) {
        try {
            evaluate(claim);
        } catch (LeaseLost e) {
            log.warn("평가 실행 {} 실행권을 잃어 멈춤", claim.runId());
        } catch (RuntimeException e) {
            // 예상하지 못한 오류: 실행권이 만료되면 다음 작업자가 대기 문항부터 다시 한다
            log.error("평가 실행 {} 처리 중 오류", claim.runId(), e);
        }
    }

    private void evaluate(Claim claim) {
        Scope scope = new Scope(Long.toString(claim.companyId()), Long.toString(claim.handoverId()));
        Optional<EvalResult> pending = evalRunStore.findNextPending(claim, lease);
        while (pending.isPresent()) {
            try {
                evaluateQuestion(claim, scope, pending.get());
            } catch (EvalAiException e) {
                // 전체 진행 불가: 남은 문항은 대기로 둔 채 실행을 끝낸다
                log.error("평가 실행 {} 실패: {}", claim.runId(), e.getMessage());
                evalRunStore.fail(claim, lease, e.code());
                return;
            }
            pending = evalRunStore.findNextPending(claim, lease);
        }
        record(claim, scope);
    }

    /** 문항 하나. 문항 오류는 여기서 error 로 저장하고, 실행 전체 오류(fatal)만 밖으로 던진다 */
    private void evaluateQuestion(Claim claim, Scope scope, EvalResult result) {
        Call call = new Call(scope, runScope(claim), UUID.randomUUID().toString());

        Answer answer;
        try {
            answer = answer(call, new AnswerRequest(scope, result.getQuestion(), result.getSearchMode()));
        } catch (EvalAiException e) {
            if (e.fatal()) throw e;
            log.warn("평가 결과 {} 답 실패: {}", result.getId(), e.getMessage());
            evalRunStore.saveError(claim, lease, result.getId(), null, NO_EVIDENCE, List.of());
            return;
        }

        gradeAnswer(claim, call, result, answer);
    }

    private void gradeAnswer(Claim claim, Call call, EvalResult result, Answer answer) {
        List<AiCall> calls = new ArrayList<>();
        if (answer.aiCalls() != null) calls.addAll(answer.aiCalls());
        List<Span> evidence = answer.evidence() == null ? List.of() : answer.evidence();
        String evidenceJson = objectMapper.writeValueAsString(evidence);

        if (answer.answer() == null || answer.answer().isBlank()) {
            log.warn("평가 결과 {} 빈 답", result.getId());
            evalRunStore.saveError(claim, lease, result.getId(), answer.answer(), evidenceJson, calls);
            return;
        }

        Grade grade;
        try {
            grade = grading.grade(call, toGradeRequest(claim, call.scope(), result, answer.answer()));
        } catch (EvalAiException e) {
            if (e.fatal()) throw e;
            log.warn("평가 결과 {} 채점 실패: {}", result.getId(), e.getMessage());
            evalRunStore.saveError(claim, lease, result.getId(), answer.answer(), evidenceJson, calls);
            return;
        }

        if (grade.aiCalls() != null) calls.addAll(grade.aiCalls());
        String factJudgements = objectMapper.writeValueAsString(grade.factJudgements());
        evalRunStore.saveGraded(
                claim, lease, result.getId(), answer.answer(), evidenceJson, factJudgements, grade.score(), calls);
    }

    private GradeRequest toGradeRequest(Claim claim, Scope scope, EvalResult result, String answer) {
        return new GradeRequest(
                scope,
                Long.toString(claim.runId()),
                result.getId().toString(),
                result.getQuestion(),
                result.getExpectedAnswer(),
                EvalJson.readList(objectMapper, result.getRequiredFacts(), EvalJson.FACTS),
                EvalJson.readList(objectMapper, result.getOptionalFacts(), EvalJson.FACTS),
                answer);
    }

    /** IAPI-007 은 총 answerAttempts 번(1초 간격) 부른다. 채점 재시도는 AI 서버(IAPI-009)가 한다 */
    private Answer answer(Call call, AnswerRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return betabotAnswers.answer(call, request);
            } catch (EvalAiException e) {
                if (e.fatal() || !e.retryable() || attempt >= answerAttempts) throw e;
                RetryWait.sleep(answerRetryWaitMs);
            }
        }
    }

    private void record(Claim claim, Scope scope) {
        UUID recordId = evalRunStore.recordId(claim, lease);
        EvalRun run = evalRunStore.getRun(claim.runId());
        RecordRequest request = evalRecords.toRequest(scope, run, recordId, evalRunStore.listResults(claim.runId()));
        Call call = new Call(scope, runScope(claim), UUID.randomUUID().toString());

        try {
            Recorded recorded = recording.record(call, request);
            evalRunStore.complete(claim, lease, recorded.url());
        } catch (EvalAiException e) {
            log.error("평가 실행 {} LangSmith 기록 실패: {}", claim.runId(), e.getMessage());
            evalRunStore.recordFailed(claim, lease, e.code());
        }
    }

    // TODO(X-Run-Scope) 서명 방식이 정해지면 백엔드가 발급한 토큰으로 바꾼다 (EVAL_PENDING_INTEGRATIONS.md)
    static String runScope(Claim claim) {
        return "eval-run:" + claim.runId();
    }
}
