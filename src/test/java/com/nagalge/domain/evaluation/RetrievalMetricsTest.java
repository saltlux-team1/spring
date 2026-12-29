package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;
import com.nagalge.domain.evaluation.service.RetrievalMetrics;
import com.nagalge.domain.evaluation.service.RetrievalMetrics.Scores;
import com.nagalge.domain.evaluation.service.RetrievalMetrics.Summary;

import org.junit.jupiter.api.*;

import java.util.Arrays;
import java.util.List;

class RetrievalMetricsTest {
    private static final Span GOLD_A = new Span("4101", 120, 155);
    private static final Span GOLD_B = new Span("4102", 0, 40);

    @Test
    @DisplayName("같은 문서이고 글자 구간이 겹쳐야 적중. 맞닿기만 하거나 다른 문서면 아니다")
    void hit() {
        assertThat(RetrievalMetrics.hit(new Span("4101", 150, 300), GOLD_A)).isTrue();
        assertThat(RetrievalMetrics.hit(new Span("4101", 100, 121), GOLD_A)).isTrue();
        assertThat(RetrievalMetrics.hit(new Span("4101", 155, 200), GOLD_A)).isFalse();
        assertThat(RetrievalMetrics.hit(new Span("4101", 0, 120), GOLD_A)).isFalse();
        assertThat(RetrievalMetrics.hit(new Span("9999", 120, 155), GOLD_A)).isFalse();
        assertThat(RetrievalMetrics.hit(Span.of("4101", null, 155), GOLD_A)).isFalse();
    }

    @Test
    @DisplayName("Recall@5·Precision@5·역순위는 상위 5개와 첫 적중 순위로 낸다")
    void scores() {
        List<Span> ranked = List.of(
                new Span("1", 0, 10), new Span("4101", 130, 140), new Span("4101", 140, 150),
                new Span("2", 0, 10), new Span("3", 0, 10), new Span("4102", 10, 20));

        Scores s = RetrievalMetrics.of(ranked, List.of(GOLD_A, GOLD_B));

        assertThat(s.recall()).isEqualTo(0.5); // B 는 6위라 상위 5개 밖
        assertThat(s.precision()).isEqualTo(0.4); // 2위·3위 적중 / 5
        assertThat(s.reciprocalRank()).isEqualTo(0.5); // 첫 적중 2위
    }

    @Test
    @DisplayName("적중이 없으면 0, 정답 구간이 없으면 지표에서 빼고, 평균은 있는 문항만으로 낸다")
    void averageSkipsMissingGold() {
        Scores none = RetrievalMetrics.of(List.of(new Span("1", 0, 10)), List.of(GOLD_A));
        assertThat(none).isEqualTo(new Scores(0, 0, 0));
        assertThat(RetrievalMetrics.of(List.of(), List.of())).isNull();
        assertThat(RetrievalMetrics.of(List.of(), null)).isNull();

        Scores full = RetrievalMetrics.of(List.of(GOLD_A), List.of(GOLD_A));
        Summary avg = RetrievalMetrics.average(Arrays.asList(none, null, full));
        assertThat(avg.recallAt5()).isEqualTo(0.5);
        assertThat(avg.precisionAt5()).isEqualTo(0.1);
        assertThat(avg.mrr()).isEqualTo(0.5);
        assertThat(avg.questions()).isEqualTo(2);

        assertThat(RetrievalMetrics.average(List.of())).isEqualTo(new Summary(null, null, null, 0));
    }
}
