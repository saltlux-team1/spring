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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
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
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<List<Span>> SPANS = new TypeReference<>() {};
    private static final TypeReference<List<FactJudgement>> JUDGEMENTS = new TypeReference<>() {};

    private final EvalRunStore store;
    private final BetabotAnswers answers;
    private final Grading grading;
    private final Recording recording;
    private final ObjectMapper json;
    private final Duration lease;
    private final int answerAttempts;
    private final long answerRetryWaitMs;

    public EvalRunJob(EvalRunStore store, BetabotAnswers answers, Grading grading, Recording recording,
                      ObjectMapper json,
                      @Value("${nagalge.eval.lease-seconds:300}") long leaseSeconds,
                      @Value("${nagalge.eval.answer-attempts:2}") int answerAttempts,
                      @Value("${nagalge.eval.answer-retry-wait-ms:1000}") long answerRetryWaitMs) {
        this.store = store;
        this.answers = answers;
        this.grading = grading;
        this.recording = recording;
        this.json = json;
        this.lease = Duration.ofSeconds(leaseSeconds);
        this.answerAttempts = Math.max(1, answerAttempts);
        this.answerRetryWaitMs = answerRetryWaitMs;
    }

    @Scheduled(fixedDelayString = "${nagalge.eval.interval:5000}", initialDelayString = "${nagalge.eval.interval:5000}")
    public void poll() {
        while (runOnce()) {
            // 잡을 수 있는 실행이 없을 때까지
        }
    }

    /** 실행 하나를 잡아 끝까지(또는 실행권을 잃을 때까지) 처리한다. 잡은 실행이 없으면 false */
    public boolean runOnce() {
        Claim claim = store.claim(lease);
        if (claim == null) return false;
        try {
            process(claim);
        } catch (LeaseLost e) {
            log.warn("평가 실행 {} 실행권을 잃어 멈춤", claim.runId());
        } catch (RuntimeException e) {
            // 예상하지 못한 오류: 실행권이 만료되면 다음 작업자가 대기 문항부터 다시 한다
            log.error("평가 실행 {} 처리 중 오류", claim.runId(), e);
        }
        return true;
    }

    private void process(Claim claim) {
        Scope scope = new Scope(Long.toString(claim.companyId()), Long.toString(claim.handoverId()));
        EvalResult row;
        while ((row = store.nextPending(claim, lease)) != null) {
            try {
                handle(claim, scope, row);
            } catch (EvalAiException e) {
                // 전체 진행 불가: 남은 문항은 대기로 둔 채 실행을 끝낸다
                log.error("평가 실행 {} 실패: {}", claim.runId(), e.getMessage());
                store.fail(claim, lease, e.code());
                return;
            }
        }
        record(claim, scope);
    }

    /** 문항 하나. 문항 오류는 여기서 error 로 저장하고, 실행 전체 오류(fatal)만 밖으로 던진다 */
    private void handle(Claim claim, Scope scope, EvalResult row) {
        Call call = new Call(scope, runScope(claim), UUID.randomUUID().toString());
        List<AiCall> calls = new ArrayList<>();

        Answer answer;
        try {
            answer = answer(call, new AnswerRequest(scope, row.question(), row.searchMode()));
        } catch (EvalAiException e) {
            if (e.fatal()) throw e;
            log.warn("평가 결과 {} 답 실패: {}", row.id(), e.getMessage());
            store.saveError(claim, lease, row.rawId(), null, "[]", calls);
            return;
        }
        if (answer.aiCalls() != null) calls.addAll(answer.aiCalls());
        List<Span> evidence = answer.evidence() == null ? List.of() : answer.evidence();
        String evidenceJson = json.writeValueAsString(evidence);
        if (answer.answer() == null || answer.answer().isBlank()) {
            log.warn("평가 결과 {} 빈 답", row.id());
            store.saveError(claim, lease, row.rawId(), answer.answer(), evidenceJson, calls);
            return;
        }

        Grade grade;
        try {
            grade = grading.grade(call, new GradeRequest(scope, Long.toString(claim.runId()), row.id(),
                    row.question(), row.expectedAnswer(), read(row.requiredFacts(), STRINGS, List.of()),
                    read(row.optionalFacts(), STRINGS, List.of()), answer.answer()));
        } catch (EvalAiException e) {
            if (e.fatal()) throw e;
            log.warn("평가 결과 {} 채점 실패: {}", row.id(), e.getMessage());
            store.saveError(claim, lease, row.rawId(), answer.answer(), evidenceJson, calls);
            return;
        }
        if (grade.aiCalls() != null) calls.addAll(grade.aiCalls());
        store.saveGraded(claim, lease, row.rawId(), answer.answer(), evidenceJson,
                json.writeValueAsString(grade.factJudgements()), grade.score(), calls);
    }

    /** IAPI-007 은 총 answerAttempts 번(1초 간격) 부른다. 채점 재시도는 AI 서버(IAPI-009)가 한다 */
    private Answer answer(Call call, AnswerRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return answers.answer(call, request);
            } catch (EvalAiException e) {
                if (e.fatal() || !e.retryable() || attempt >= answerAttempts) throw e;
                sleep(answerRetryWaitMs);
            }
        }
    }

    private void record(Claim claim, Scope scope) {
        UUID recordId = store.recordId(claim, lease);
        EvalRun run = store.run(claim.runId());
        List<EvalResult> rows = store.rows(claim.runId());
        RecordRequest request = new RecordRequest(scope, run.id(), recordId, run.purpose(), run.searchMode(),
                run.startedAt(), summaries(run, rows), rows.stream().map(this::item).toList());
        Call call = new Call(scope, runScope(claim), UUID.randomUUID().toString());
        try {
            Recorded recorded = recording.record(call, request);
            store.complete(claim, lease, recorded.url());
        } catch (EvalAiException e) {
            log.error("평가 실행 {} LangSmith 기록 실패: {}", claim.runId(), e.getMessage());
            store.recordFailed(claim, lease, e.code());
        }
    }

    /** 검색 방식별 집계. 정확도 = 채점한 문항 점수 평균 ÷ 5, 검색 지표는 채점한 문항만으로 */
    List<ModeSummary> summaries(EvalRun run, List<EvalResult> rows) {
        List<String> modes = run.searchMode().equals("compare") ? List.of("graph", "vector") : List.of("graph");
        List<ModeSummary> out = new ArrayList<>();
        for (String mode : modes) {
            List<EvalResult> mine = rows.stream().filter(r -> r.searchMode().equals(mode)).toList();
            List<EvalResult> graded = mine.stream().filter(r -> r.result().equals("graded")).toList();
            OptionalDouble avg = graded.stream().mapToInt(r -> r.score().intValue()).average();
            var metrics = RetrievalMetrics.average(graded.stream()
                    .map(r -> RetrievalMetrics.of(read(r.evidence(), SPANS, List.of()),
                            read(r.evidenceSpans(), SPANS, null)))
                    .toList());
            out.add(new ModeSummary(mode, avg.isPresent() ? avg.getAsDouble() / 5 : null,
                    metrics.recallAt5(), metrics.precisionAt5(), metrics.mrr(), graded.size(),
                    (int) mine.stream().filter(r -> r.result().equals("error")).count(),
                    mine.stream().map(EvalResult::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add)));
        }
        return out;
    }

    private RecordItem item(EvalResult r) {
        return new RecordItem(r.id(), r.searchMode(), r.question(), r.expectedAnswer(), r.answer(), r.result(),
                r.score() == null ? null : r.score().intValue(), read(r.factJudgements(), JUDGEMENTS, List.of()),
                read(r.evidenceSpans(), SPANS, List.of()), read(r.evidence(), SPANS, List.of()));
    }

    // TODO(X-Run-Scope) 서명 방식이 정해지면 백엔드가 발급한 토큰으로 바꾼다 (EVAL_PENDING_INTEGRATIONS.md)
    private static String runScope(Claim claim) {
        return "eval-run:" + claim.runId();
    }

    private <T> T read(String raw, TypeReference<T> type, T fallback) {
        return raw == null ? fallback : json.readValue(raw, type);
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
