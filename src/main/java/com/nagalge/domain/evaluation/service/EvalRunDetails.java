package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.FactJudgement;
import com.nagalge.domain.evaluation.dto.EvalAiDto.ModeSummary;
import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;
import com.nagalge.domain.evaluation.dto.EvalRunDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * API-058 응답을 저장된 실행·결과 행으로 만든다. LangSmith 를 부르지 않는다.
 * 검색 지표는 LangSmith 에 기록하는 값(EvalRecords)과 같은 계산을 쓴다.
 */
@Component
public class EvalRunDetails {
    private static final int FULL_SCORE = 5;
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<List<Span>> SPANS = new TypeReference<>() {};
    private static final TypeReference<List<FactJudgement>> JUDGEMENTS = new TypeReference<>() {};

    private final EvalRecords records;
    private final ObjectMapper json;

    public EvalRunDetails(EvalRecords records, ObjectMapper json) {
        this.records = records;
        this.json = json;
    }

    public DetailResponse of(EvalRun run, List<EvalResult> rows) {
        List<ModeSummary> modes = records.summaries(run, rows);
        return new DetailResponse(Run.of(run, rows),
                new Retrieval(scores(modes, "graph"), scores(modes, "vector")),
                rows.stream().filter(EvalRunDetails::failed).map(this::failure).toList());
    }

    /** 5점이 아닌 채점 문항과 처리 오류 문항. 대기 문항은 아직 실패가 아니다 */
    private static boolean failed(EvalResult r) {
        return r.result().equals("error") || r.result().equals("graded") && r.score().intValue() < FULL_SCORE;
    }

    private static RetrievalScores scores(List<ModeSummary> modes, String mode) {
        return modes.stream().filter(m -> m.searchMode().equals(mode)).findFirst()
                .map(m -> new RetrievalScores(m.recallAt5(), m.precisionAt5(), m.mrr()))
                .orElse(null);
    }

    private Failure failure(EvalResult r) {
        return new Failure(r.searchMode(), r.question(), r.expectedAnswer(), r.answer(), r.result(),
                read(r.requiredFacts(), STRINGS), read(r.optionalFacts(), STRINGS),
                read(r.evidenceSpans(), SPANS), read(r.evidence(), SPANS),
                r.factJudgements() == null ? null : verdicts(read(r.factJudgements(), JUDGEMENTS)),
                r.score() == null ? null : r.score().intValue());
    }

    private static FactVerdicts verdicts(List<FactJudgement> judgements) {
        return new FactVerdicts(verdicts(judgements, "required"), verdicts(judgements, "optional"));
    }

    // 채점(IAPI-009)이 사실 순서대로 판정을 주므로 저장된 순서를 그대로 쓴다
    private static List<String> verdicts(List<FactJudgement> judgements, String kind) {
        return judgements.stream().filter(j -> j.kind().equals(kind)).map(FactJudgement::verdict).toList();
    }

    private <T> List<T> read(String raw, TypeReference<List<T>> type) {
        return raw == null ? List.of() : json.readValue(raw, type);
    }
}
