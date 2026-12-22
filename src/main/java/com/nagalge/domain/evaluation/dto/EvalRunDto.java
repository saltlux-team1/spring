package com.nagalge.domain.evaluation.dto;

import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

public class EvalRunDto {
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    /** API-055 요청: 골든셋 용도와 근거 검색 방식 */
    public record StartRequest(
            @NotNull @Pattern(regexp = "dev|test") String purpose,
            @NotNull @Pattern(regexp = "graph|compare") String searchMode) {}

    /** API-055 응답 */
    public record RunResponse(Run run) {}

    /**
     * API-056 응답. 이미 completed 인 실행이면 기존 결과와 notice = already_done
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordRetryResponse(Run run, String notice) {}

    /** API-056 멱등 확인용 요청 내용 (경로의 실행 ID) */
    public record RecordRetryRequest(String runId) {}

    /** 진행: 모든 검색 방식의 결과가 나온(대기가 아닌) 문항 수 / 고정한 문항 수 */
    public record Progress(int done, int total) {}

    /** 방식별 답변 정확도 = 채점한 문항 점수 평균 ÷ 5. 채점한 문항이 없거나 쓰지 않는 방식이면 null */
    public record Accuracy(Double graph, Double vector) {}

    /** 방식별 비용(USD). 쓰지 않는 방식이면 null */
    public record Cost(Double graph, Double vector) {}

    /** 평가 실행 하나 (API-055·057 공통) */
    public record Run(String id, String purpose, String searchMode, String status,
                      OffsetDateTime startedAt, OffsetDateTime finishedAt,
                      Progress progress, Accuracy accuracy, int errorCount, Cost costUsd,
                      String langsmithUrl, String failureCode) {

        public static Run of(EvalRun run, List<EvalResult> results) {
            boolean compare = run.searchMode().equals("compare");
            // 문항마다 아직 대기 중인 방식이 있는지
            Map<String, Boolean> pendingByQuestion = new HashMap<>();
            for (EvalResult r : results) {
                pendingByQuestion.merge(r.question(), r.result().equals("pending"), Boolean::logicalOr);
            }
            int done = (int) pendingByQuestion.values().stream().filter(p -> !p).count();
            int errors = (int) results.stream().filter(r -> r.result().equals("error")).count();
            return new Run(run.id(), run.purpose(), run.searchMode(), run.status(),
                    kst(run.startedAt()), kst(run.finishedAt()),
                    new Progress(done, pendingByQuestion.size()),
                    new Accuracy(accuracy(results, "graph"), compare ? accuracy(results, "vector") : null),
                    errors,
                    new Cost(cost(results, "graph"), compare ? cost(results, "vector") : null),
                    run.langsmithUrl(), run.failureCode());
        }

        private static Double accuracy(List<EvalResult> results, String mode) {
            OptionalDouble average = results.stream()
                    .filter(r -> r.searchMode().equals(mode) && r.result().equals("graded"))
                    .mapToInt(r -> r.score().intValue())
                    .average();
            return average.isPresent() ? average.getAsDouble() / 5 : null;
        }

        private static Double cost(List<EvalResult> results, String mode) {
            return results.stream()
                    .filter(r -> r.searchMode().equals(mode))
                    .map(EvalResult::costUsd)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .doubleValue();
        }

        private static OffsetDateTime kst(OffsetDateTime time) {
            return time == null ? null : time.withOffsetSameInstant(KST);
        }
    }
}
