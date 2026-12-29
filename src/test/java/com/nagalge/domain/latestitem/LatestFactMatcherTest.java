package com.nagalge.domain.latestitem;

import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.CandidateDetail;
import com.nagalge.domain.latestitem.service.LatestFactMatcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

// LATEST-002 확정한 후보와 그래프의 값 잇기
class LatestFactMatcherTest {
    private final LatestFactMatcher latestFactMatcher = new LatestFactMatcher();
    private final CandidateDetail old = candidate(1, 11, "매월 10일", null);
    private final CandidateDetail latest = candidate(2, 12, "매월 15일", LocalDate.of(2026, 11, 15));

    @Test
    @DisplayName("조각, 값, 날짜가 모두 같은 값을 찾는다")
    void matchesByChunkValueAndDate() {
        List<DraftFact> facts = List.of(
                fact("a", "7", "결제일", 11, " 매월 10일 ", null),
                fact("b", "7", "결제일", 12, "매월 15일", "2026-11-15"),
                fact("other-chunk", "7", "결제일", 13, "매월 15일", "2026-11-15"),
                fact("other-date", "7", "결제일", 12, "매월 15일", "2026-11-14"));

        var matched = latestFactMatcher.match("결제일", List.of(old, latest), latest, facts);

        assertEquals("b", matched.selected().factId());
        assertEquals(List.of("a", "b"), matched.candidateFactIds());
    }

    @Test
    @DisplayName("같은 값이 여러 문항에 있으면 다른 후보와 겹치는 문항을 쓴다")
    void prefersQuestionSharedWithOtherCandidates() {
        List<DraftFact> facts = List.of(
                fact("lonely", "6", "결제일", 12, "매월 15일", "2026-11-15"),
                fact("a", "7", "지급일", 11, "매월 10일", null),
                fact("b", "7", "지급일", 12, "매월 15일", "2026-11-15"));

        var matched = latestFactMatcher.match("결제일", List.of(old, latest), latest, facts);

        assertEquals("b", matched.selected().factId());
        assertEquals(List.of("a", "b"), matched.candidateFactIds());
    }

    @Test
    @DisplayName("같은 문항에 같은 값이 여러 번 있으면 이름이 같은 것을 쓴다")
    void prefersSameName() {
        List<DraftFact> facts = List.of(
                fact("delivery", "7", "납품일", 12, "매월 15일", "2026-11-15"),
                fact("payment", "7", "결제일", 12, "매월 15일", "2026-11-15"));

        assertEquals("payment",
                latestFactMatcher.match("결제일", List.of(latest), latest, facts).selected().factId());
    }

    @Test
    @DisplayName("다른 문항에서 뽑은 후보는 뺀다")
    void skipsCandidatesOfOtherQuestion() {
        List<DraftFact> facts = List.of(
                fact("a", "6", "결제일", 11, "매월 10일", null),
                fact("b", "7", "결제일", 12, "매월 15일", "2026-11-15"));

        assertEquals(List.of("b"),
                latestFactMatcher.match("결제일", List.of(old, latest), latest, facts).candidateFactIds());
    }

    @Test
    @DisplayName("확정한 값이 그래프에 없으면 조용히 넘기지 않고 실패한다")
    void failsWhenSelectedIsMissing() {
        assertThrows(IllegalStateException.class,
                () -> latestFactMatcher.match("결제일", List.of(old), old, List.of()));
    }

    private static CandidateDetail candidate(long id, long chunkId, String value, LocalDate decidedOn) {
        return new CandidateDetail(id, 1, chunkId, value, decidedOn, "a.pdf", "1쪽", null, false, false);
    }

    private static DraftFact fact(
            String factId, String questionId, String item, long chunkId, String value, String decidedOn) {
        return new DraftFact(factId, "1", questionId, item, value, decidedOn, Map.of(),
                List.of(new Source(Long.toString(chunkId), "a.pdf", "1쪽", null, "material")));
    }
}
