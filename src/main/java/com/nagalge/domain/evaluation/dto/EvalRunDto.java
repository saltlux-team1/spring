package com.nagalge.domain.evaluation.dto;

import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** 평가 실행 API (API-055~058)의 요청과 응답. 화면  ←── EvalRunDto ──→  EvalRunController */
public class EvalRunDto {
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    /** API-055 요청: 골든셋 용도와 근거 검색 방식 */
    public record StartRequest(
            @NotNull @Pattern(regexp = "dev|test") String purpose,
            @NotNull @Pattern(regexp = "graph|compare") String searchMode
    ) {}

    /** API-055 응답 */
    public record RunResponse(Run run) {}

    /** API-057 응답. 최근 실행부터 */
    public record ListResponse(List<Run> items) {}

    /** API-058 응답. failures: 1~4점 문항과 처리 오류 문항 */
    public record DetailResponse(
            Run run,
            Retrieval retrieval,
            List<Failure> failures
    ) {}

    /** 방식별 근거 검색 지표. 답변 정확도(run.accuracy)와 따로 준다. 쓰지 않는 방식이면 null */
    public record Retrieval(
            RetrievalScores graph,
            RetrievalScores vector
    ) {}

    /** 정답 구간이 있는 채점 문항의 평균. 그런 문항이 없으면 값이 null */
    public record RetrievalScores(
            Double recallAt5,
            Double precisionAt5,
            Double mrr
    ) {}

    /**
     * API-058 실패 사례 하나. 모두 평가 시작 때 고정했거나 그때 저장한 값이다.
     * evidence_spans: 정답 구간, evidence: 검색 순위순 조각. 오류 문항은 factVerdicts·score 가 null
     */
    public record Failure(
            String searchMode,
            String question,
            String expectedAnswer,
            String answer,
            String result,
            List<String> requiredFacts,
            List<String> optionalFacts,
            @JsonProperty("evidence_spans") List<Span> evidenceSpans,
            List<Span> evidence,
            FactVerdicts factVerdicts,
            Integer score
    ) {}

    /** 사실별 판정 (correct / missing / wrong). requiredFacts·optionalFacts 와 같은 순서 */
    public record FactVerdicts(
            List<String> required,
            List<String> optional
    ) {}

    /**
     * API-056 응답. 이미 completed 인 실행이면 기존 결과와 notice = already_done
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordRetryResponse(
            Run run,
            String notice
    ) {}

    /** API-056 멱등 확인용 요청 내용 (경로의 실행 ID) */
    public record RecordRetryRequest(String runId) {}

    /** 진행: 모든 검색 방식의 결과가 나온(대기가 아닌) 문항 수 / 고정한 문항 수 */
    public record Progress(
            int done,
            int total
    ) {}

    /** 방식별 답변 정확도 = 채점한 문항 점수 평균 ÷ 5. 채점한 문항이 없거나 쓰지 않는 방식이면 null */
    public record Accuracy(
            Double graph,
            Double vector
    ) {}

    /** 방식별 비용(USD). 쓰지 않는 방식이면 null */
    public record Cost(
            Double graph,
            Double vector
    ) {}

    /** 검색 방식 하나의 합계 */
    public record ModeTotals(
            long graded,
            long scoreSum,
            long errors,
            BigDecimal costUsd
    ) {
        static final ModeTotals NONE = new ModeTotals(0, 0, 0, BigDecimal.ZERO);

        static ModeTotals of(EvalResult result) {
            boolean graded = result.getResult().equals(EvalResult.GRADED);
            return new ModeTotals(graded ? 1 : 0, graded ? result.getScore().intValue() : 0,
                    result.getResult().equals(EvalResult.ERROR) ? 1 : 0, result.getCostUsd());
        }

        ModeTotals plus(ModeTotals other) {
            return new ModeTotals(graded + other.graded, scoreSum + other.scoreSum, errors + other.errors,
                    costUsd.add(other.costUsd));
        }

        Double accuracy() {
            return graded == 0 ? null : (double) scoreSum / graded / EvalResult.FULL_SCORE;
        }
    }

    /** 평가 실행 하나 (API-055~058 공통) */
    public record Run(
            String id,
            String purpose,
            String searchMode,
            String status,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            Progress progress,
            Accuracy accuracy,
            int errorCount,
            Cost costUsd,
            String langsmithUrl,
            String failureCode
    ) {

        /** 결과 행으로 바로 집계한다 (API-055·056·058) */
        public static Run of(EvalRun run, List<EvalResult> results) {
            // 문항마다 아직 대기 중인 방식이 있는지
            Map<String, Boolean> pendingByQuestion = new HashMap<>();
            Map<String, ModeTotals> totals = new HashMap<>();
            for (EvalResult result : results) {
                boolean pending = result.getResult().equals(EvalResult.PENDING);
                pendingByQuestion.merge(result.getQuestion(), pending, Boolean::logicalOr);
                totals.merge(result.getSearchMode(), ModeTotals.of(result), ModeTotals::plus);
            }
            int done = (int) pendingByQuestion.values().stream().filter(anyPending -> !anyPending).count();
            return of(run, new Progress(done, pendingByQuestion.size()), totals);
        }

        /** 이미 집계한 값으로 만든다 (API-057). totals 의 키는 검색 방식 */
        public static Run of(EvalRun run, Progress progress, Map<String, ModeTotals> totals) {
            ModeTotals graph = totals.getOrDefault(EvalResult.GRAPH, ModeTotals.NONE);
            ModeTotals vector = totals.getOrDefault(EvalResult.VECTOR, ModeTotals.NONE);
            boolean compare = run.getSearchMode().equals(EvalRun.COMPARE);

            return new Run(
                    run.getId().toString(),
                    run.getPurpose(),
                    run.getSearchMode(),
                    run.getStatus(),
                    toKst(run.getStartedAt()),
                    toKst(run.getFinishedAt()),
                    progress,
                    new Accuracy(graph.accuracy(), compare ? vector.accuracy() : null),
                    (int) (graph.errors() + vector.errors()),
                    new Cost(graph.costUsd().doubleValue(), compare ? vector.costUsd().doubleValue() : null),
                    run.getLangsmithUrl(),
                    run.getFailureCode());
        }

        private static OffsetDateTime toKst(OffsetDateTime time) {
            return time == null ? null : time.withOffsetSameInstant(KST);
        }
    }
}
