package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;

import java.util.List;
import java.util.Objects;

/**
 * 근거 검색 지표 (검색 방식별). JOB-10 이 기록하고 API-058 이 같은 계산으로 보여 준다.
 * 적중: 검색 조각의 doc_id 가 정답 구간과 같고 글자 구간도 겹칠 때만. 같은 문서라도 다른 구간이면 아니다.
 */
public final class RetrievalMetrics {
    public static final int K = 5;

    private RetrievalMetrics() {}

    /** 문항 하나의 점수 */
    public record Scores(
            double recall,
            double precision,
            double reciprocalRank
    ) {}

    /** 여러 문항의 평균. 정답 구간이 있는 문항이 없으면 null */
    public record Summary(
            Double recallAt5,
            Double precisionAt5,
            Double mrr,
            int questions
    ) {}

    public static boolean hit(Span found, Span gold) {
        return found.docId() != null && found.docId().equals(gold.docId())
                && found.startChar() < gold.endChar() && gold.startChar() < found.endChar();
    }

    private static boolean hitsAny(Span found, List<Span> gold) {
        return gold.stream().anyMatch(goldSpan -> hit(found, goldSpan));
    }

    /**
     * ranked: 검색 순위순 조각, gold: 정답 구간 (비어 있으면 null — 지표에서 뺀다)
     * Recall@5 = 상위 5개가 맞힌 정답 구간 수 / 정답 구간 수
     * Precision@5 = 상위 5개 중 적중한 조각 수 / 5
     * MRR 의 한 항 = 1 / 처음 적중한 순위 (없으면 0)
     */
    public static Scores of(List<Span> ranked, List<Span> gold) {
        if (gold == null || gold.isEmpty()) return null;
        List<Span> top = ranked.subList(0, Math.min(K, ranked.size()));
        long found = gold.stream().filter(goldSpan -> top.stream().anyMatch(span -> hit(span, goldSpan))).count();
        long hits = top.stream().filter(span -> hitsAny(span, gold)).count();
        double reciprocalRank = 0;
        for (int i = 0; i < ranked.size(); i++) {
            if (hitsAny(ranked.get(i), gold)) {
                reciprocalRank = 1.0 / (i + 1);
                break;
            }
        }
        return new Scores((double) found / gold.size(), (double) hits / K, reciprocalRank);
    }

    public static Summary average(List<Scores> scores) {
        List<Scores> present = scores.stream().filter(Objects::nonNull).toList();
        if (present.isEmpty()) return new Summary(null, null, null, 0);
        return new Summary(
                present.stream().mapToDouble(Scores::recall).average().orElseThrow(),
                present.stream().mapToDouble(Scores::precision).average().orElseThrow(),
                present.stream().mapToDouble(Scores::reciprocalRank).average().orElseThrow(),
                present.size());
    }
}
