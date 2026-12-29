package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;
import com.nagalge.domain.evaluation.dto.EvalRunDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.service.EvalRecords;
import com.nagalge.domain.evaluation.service.EvalRunDetails;

import org.junit.jupiter.api.*;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;

class EvalRunDetailsTest {
    private static final String GOLD = "[{\"doc_id\":\"4101\",\"start_char\":120,\"end_char\":155}]";
    private static final String MISS_THEN_HIT = "[{\"doc_id\":\"4101\",\"start_char\":20,\"end_char\":90},"
            + "{\"doc_id\":\"4101\",\"start_char\":130,\"end_char\":180}]";

    private final JsonMapper json = JsonMapper.builder().build();
    private final EvalRunDetails details = new EvalRunDetails(new EvalRecords(json), json);

    private static EvalRun run(String mode) {
        EvalRun run = mock(EvalRun.class);
        when(run.getId()).thenReturn(61L);
        when(run.getSearchMode()).thenReturn(mode);
        return run;
    }

    private static EvalResult row(String mode, String question, String result, Integer score) {
        EvalResult r = mock(EvalResult.class);
        when(r.getSearchMode()).thenReturn(mode);
        when(r.getQuestion()).thenReturn(question);
        when(r.getResult()).thenReturn(result);
        when(r.getScore()).thenReturn(score == null ? null : score.shortValue());
        when(r.getCostUsd()).thenReturn(BigDecimal.ZERO);
        when(r.getRequiredFacts()).thenReturn("[\"매월 마지막 영업일\",\"오후 6시\"]");
        when(r.getOptionalFacts()).thenReturn("[\"휴일이면 앞당김\"]");
        when(r.getEvidenceSpans()).thenReturn(GOLD);
        when(r.getEvidence()).thenReturn(MISS_THEN_HIT);
        return r;
    }

    @Test
    @DisplayName("1~4점과 오류 문항만 실패 사례에 담고, 5점과 대기 문항은 뺀다")
    void failuresOnly() {
        List<EvalResult> rows = List.of(row("graph", "1점", "graded", 1), row("graph", "4점", "graded", 4),
                row("graph", "5점", "graded", 5), row("graph", "오류", "error", null),
                row("graph", "대기", "pending", null));

        assertThat(details.toDetail(run("graph"), rows).failures()).extracting(Failure::question)
                .containsExactly("1점", "4점", "오류");
    }

    @Test
    @DisplayName("사실별 판정을 필수·부가로 나눠 사실과 같은 순서로 주고, 정답 구간과 검색 순위를 그대로 준다")
    void failure() {
        EvalResult r = row("vector", "월말 정산 마감일은?", "graded", 2);
        when(r.getFactJudgements()).thenReturn("""
                [{"kind":"required","fact":"매월 마지막 영업일","verdict":"wrong"},
                 {"kind":"required","fact":"오후 6시","verdict":"missing"},
                 {"kind":"optional","fact":"휴일이면 앞당김","verdict":"correct"}]""");

        Failure f = details.toDetail(run("compare"), List.of(r)).failures().getFirst();
        assertThat(f.factVerdicts()).isEqualTo(new FactVerdicts(List.of("wrong", "missing"), List.of("correct")));
        assertThat(f.score()).isEqualTo(2);
        assertThat(f.requiredFacts()).containsExactly("매월 마지막 영업일", "오후 6시");
        assertThat(f.evidenceSpans()).containsExactly(new Span("4101", 120, 155));
        assertThat(f.evidence()).containsExactly(new Span("4101", 20, 90), new Span("4101", 130, 180));
    }

    @Test
    @DisplayName("오류 문항은 판정과 점수가 null 이다")
    void error() {
        Failure f = details.toDetail(run("graph"), List.of(row("graph", "q", "error", null))).failures().getFirst();
        assertThat(f.factVerdicts()).isNull();
        assertThat(f.score()).isNull();
    }

    @Test
    @DisplayName("검색 지표는 방식별로 준다: 2위 적중이면 MRR 1/2, 채점 문항이 없으면 값이 null, 쓰지 않는 방식은 null")
    void retrieval() {
        List<EvalResult> rows = List.of(row("graph", "q", "graded", 5), row("vector", "q", "error", null));

        assertThat(details.toDetail(run("compare"), rows).retrieval()).isEqualTo(
                new Retrieval(new RetrievalScores(1.0, 0.2, 0.5), new RetrievalScores(null, null, null)));
        assertThat(details.toDetail(run("graph"), rows.subList(0, 1)).retrieval().vector()).isNull();
    }
}
