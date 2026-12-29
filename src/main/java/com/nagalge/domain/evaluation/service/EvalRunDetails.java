package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.FactJudgement;
import com.nagalge.domain.evaluation.dto.EvalAiDto.ModeSummary;
import com.nagalge.domain.evaluation.dto.EvalRunDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * API-058 응답을 저장된 실행·결과 행으로 만든다. LangSmith 를 부르지 않는다.
 * 검색 지표는 LangSmith 에 기록하는 값(EvalRecords)과 같은 계산을 쓴다.
 */
@Component
public class EvalRunDetails {
    // 채점(IAPI-009)이 주는 사실 종류
    private static final String REQUIRED = "required";
    private static final String OPTIONAL = "optional";

    private final EvalRecords evalRecords;
    private final ObjectMapper objectMapper;

    public EvalRunDetails(EvalRecords evalRecords, ObjectMapper objectMapper) {
        this.evalRecords = evalRecords;
        this.objectMapper = objectMapper;
    }

    public DetailResponse toDetail(EvalRun run, List<EvalResult> rows) {
        List<ModeSummary> modes = evalRecords.toModeSummaries(run, rows);
        return new DetailResponse(Run.of(run, rows),
                new Retrieval(toScores(modes, EvalResult.GRAPH), toScores(modes, EvalResult.VECTOR)),
                rows.stream().filter(EvalRunDetails::isFailure).map(this::toFailure).toList());
    }

    /** 5점이 아닌 채점 문항과 처리 오류 문항. 대기 문항은 아직 실패가 아니다 */
    private static boolean isFailure(EvalResult result) {
        if (result.getResult().equals(EvalResult.ERROR)) return true;

        return result.getResult().equals(EvalResult.GRADED) && result.getScore().intValue() < EvalResult.FULL_SCORE;
    }

    private static RetrievalScores toScores(List<ModeSummary> modes, String mode) {
        return modes.stream()
                .filter(summary -> summary.searchMode().equals(mode))
                .findFirst()
                .map(summary -> new RetrievalScores(summary.recallAt5(), summary.precisionAt5(), summary.mrr()))
                .orElse(null);
    }

    private Failure toFailure(EvalResult result) {
        return new Failure(
                result.getSearchMode(),
                result.getQuestion(),
                result.getExpectedAnswer(),
                result.getAnswer(),
                result.getResult(),
                EvalJson.readList(objectMapper, result.getRequiredFacts(), EvalJson.FACTS),
                EvalJson.readList(objectMapper, result.getOptionalFacts(), EvalJson.FACTS),
                EvalJson.readList(objectMapper, result.getEvidenceSpans(), EvalJson.SPANS),
                EvalJson.readList(objectMapper, result.getEvidence(), EvalJson.SPANS),
                toFactVerdicts(result.getFactJudgements()),
                result.getScore() == null ? null : result.getScore().intValue());
    }

    // 채점하지 못한 문항(판정 없음)은 null
    private FactVerdicts toFactVerdicts(String factJudgements) {
        if (factJudgements == null) return null;

        List<FactJudgement> judgements = EvalJson.readList(objectMapper, factJudgements, EvalJson.JUDGEMENTS);
        return new FactVerdicts(listVerdicts(judgements, REQUIRED), listVerdicts(judgements, OPTIONAL));
    }

    // 채점(IAPI-009)이 사실 순서대로 판정을 주므로 저장된 순서를 그대로 쓴다
    private static List<String> listVerdicts(List<FactJudgement> judgements, String kind) {
        return judgements.stream()
                .filter(judgement -> judgement.kind().equals(kind))
                .map(FactJudgement::verdict)
                .toList();
    }
}
