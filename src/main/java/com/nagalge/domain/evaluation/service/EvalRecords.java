package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.UUID;

/**
 * IAPI-010 에 보낼 평가 기록을 저장된 실행·결과 행으로 만든다.
 * JOB-10(처음 기록)과 JOB-11(다시 기록)이 같이 써서, 같은 실행이면 언제 만들어도 같은 내용이 된다.
 * 결과 행 값을 그대로 옮기고 집계만 계산한다 (답·채점을 다시 하지 않는다).
 */
@Component
public class EvalRecords {
    private static final TypeReference<List<Span>> SPANS = new TypeReference<>() {};
    private static final TypeReference<List<FactJudgement>> JUDGEMENTS = new TypeReference<>() {};

    private final ObjectMapper objectMapper;

    public EvalRecords(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public RecordRequest toRequest(Scope scope, EvalRun run, UUID recordId, List<EvalResult> rows) {
        return new RecordRequest(scope, run.getId().toString(), recordId, run.getPurpose(), run.getSearchMode(), run.getStartedAt(),
                toModeSummaries(run, rows), rows.stream().map(this::toRecordItem).toList());
    }

    /** 검색 방식별 집계. 정확도 = 채점한 문항 점수 평균 ÷ 5, 검색 지표는 채점한 문항만으로 */
    List<ModeSummary> toModeSummaries(EvalRun run, List<EvalResult> rows) {
        List<String> modes = run.getSearchMode().equals("compare") ? List.of("graph", "vector") : List.of("graph");
        List<ModeSummary> summaries = new ArrayList<>();
        for (String mode : modes) {
            List<EvalResult> modeRows = rows.stream().filter(result -> result.getSearchMode().equals(mode)).toList();
            List<EvalResult> graded = modeRows.stream().filter(result -> result.getResult().equals("graded")).toList();
            OptionalDouble averageScore = graded.stream().mapToInt(result -> result.getScore().intValue()).average();
            RetrievalMetrics.Summary metrics = RetrievalMetrics.average(graded.stream()
                    .map(result -> RetrievalMetrics.of(read(result.getEvidence(), SPANS, List.of()),
                            read(result.getEvidenceSpans(), SPANS, null)))
                    .toList());
            summaries.add(new ModeSummary(mode, averageScore.isPresent() ? averageScore.getAsDouble() / 5 : null,
                    metrics.recallAt5(), metrics.precisionAt5(), metrics.mrr(), graded.size(),
                    (int) modeRows.stream().filter(result -> result.getResult().equals("error")).count(),
                    modeRows.stream().map(EvalResult::getCostUsd).reduce(BigDecimal.ZERO, BigDecimal::add)));
        }
        return summaries;
    }

    private RecordItem toRecordItem(EvalResult result) {
        return new RecordItem(result.getId().toString(), result.getSearchMode(), result.getQuestion(), result.getExpectedAnswer(), result.getAnswer(), result.getResult(),
                result.getScore() == null ? null : result.getScore().intValue(), read(result.getFactJudgements(), JUDGEMENTS, List.of()),
                read(result.getEvidenceSpans(), SPANS, List.of()), read(result.getEvidence(), SPANS, List.of()));
    }

    private <T> T read(String raw, TypeReference<T> type, T fallback) {
        return raw == null ? fallback : objectMapper.readValue(raw, type);
    }
}
