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

    private final EvalRecords evalRecords;
    private final ObjectMapper objectMapper;

    public EvalRunDetails(EvalRecords evalRecords, ObjectMapper objectMapper) {
        this.evalRecords = evalRecords;
        this.objectMapper = objectMapper;
    }

    public DetailResponse toDetail(EvalRun run, List<EvalResult> rows) {
        List<ModeSummary> modes = evalRecords.toModeSummaries(run, rows);
        return new DetailResponse(Run.of(run, rows),
                new Retrieval(toScores(modes, "graph"), toScores(modes, "vector")),
                rows.stream().filter(EvalRunDetails::isFailure).map(this::toFailure).toList());
    }

    /** 5점이 아닌 채점 문항과 처리 오류 문항. 대기 문항은 아직 실패가 아니다 */
    private static boolean isFailure(EvalResult result) {
        return result.getResult().equals("error") || result.getResult().equals("graded") && result.getScore().intValue() < FULL_SCORE;
    }

    private static RetrievalScores toScores(List<ModeSummary> modes, String mode) {
        return modes.stream().filter(summary -> summary.searchMode().equals(mode)).findFirst()
                .map(summary -> new RetrievalScores(summary.recallAt5(), summary.precisionAt5(), summary.mrr()))
                .orElse(null);
    }

    private Failure toFailure(EvalResult result) {
        return new Failure(result.getSearchMode(), result.getQuestion(), result.getExpectedAnswer(), result.getAnswer(), result.getResult(),
                read(result.getRequiredFacts(), STRINGS), read(result.getOptionalFacts(), STRINGS),
                read(result.getEvidenceSpans(), SPANS), read(result.getEvidence(), SPANS),
                result.getFactJudgements() == null ? null : toFactVerdicts(read(result.getFactJudgements(), JUDGEMENTS)),
                result.getScore() == null ? null : result.getScore().intValue());
    }

    private static FactVerdicts toFactVerdicts(List<FactJudgement> judgements) {
        return new FactVerdicts(listVerdicts(judgements, "required"), listVerdicts(judgements, "optional"));
    }

    // 채점(IAPI-009)이 사실 순서대로 판정을 주므로 저장된 순서를 그대로 쓴다
    private static List<String> listVerdicts(List<FactJudgement> judgements, String kind) {
        return judgements.stream().filter(judgement -> judgement.kind().equals(kind)).map(FactJudgement::verdict).toList();
    }

    private <T> List<T> read(String raw, TypeReference<List<T>> type) {
        return raw == null ? List.of() : objectMapper.readValue(raw, type);
    }
}
