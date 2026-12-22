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

    private final ObjectMapper json;

    public EvalRecords(ObjectMapper json) {
        this.json = json;
    }

    public RecordRequest request(Scope scope, EvalRun run, UUID recordId, List<EvalResult> rows) {
        return new RecordRequest(scope, run.id(), recordId, run.purpose(), run.searchMode(), run.startedAt(),
                summaries(run, rows), rows.stream().map(this::item).toList());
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

    private <T> T read(String raw, TypeReference<T> type, T fallback) {
        return raw == null ? fallback : json.readValue(raw, type);
    }
}
