package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.Group;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.Candidate;
import com.nagalge.domain.latestitem.service.LatestPicker.DatedValue;
import com.nagalge.domain.material.exception.MaterialProcessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

// LATEST-001 날짜 비교와 추천 규칙
class LatestPickerTest {
    private final LatestPicker latestPicker = new LatestPicker();

    @Test
    @DisplayName("날짜가 가장 늦은 값을 추천한다")
    void proposesLatestDate() {
        List<Candidate> candidates = pickOne(
                fact("1", "매월 10일", "2026-09-10"),
                fact("2", "매월 15일", "2026-11-15"));

        assertEquals(List.of("매월 10일", "매월 15일"), candidates.stream().map(Candidate::value).toList());
        assertEquals(List.of("매월 15일"), proposed(candidates));
    }

    @Test
    @DisplayName("날짜 없는 값이 섞여 있어도 날짜가 있는 값 가운데 가장 늦은 것을 추천하고, 날짜 없는 값도 남긴다")
    void proposesLatestAmongDatedValues() {
        List<Candidate> candidates = pickOne(
                fact("1", "매월 5일", null),
                fact("2", "매월 10일", "2026-09-10"),
                fact("3", "매월 15일", "2026-11-15"));

        assertEquals(3, candidates.size());
        assertEquals(List.of("매월 15일"), proposed(candidates));
    }

    @Test
    @DisplayName("날짜가 하나도 없으면 추천하지 않는다")
    void proposesNothingWithoutDates() {
        List<Candidate> candidates = pickOne(fact("1", "매월 10일", null), fact("2", "매월 15일", null));

        assertEquals(2, candidates.size());
        assertEquals(List.of(), proposed(candidates));
    }

    @Test
    @DisplayName("가장 늦은 날짜에 다른 값이 둘이면 추천하지 않는다")
    void proposesNothingWhenLatestDateIsTied() {
        List<Candidate> candidates = pickOne(
                fact("1", "매월 5일", "2026-03-02"),
                fact("2", "매월 10일", "2026-09-20"),
                fact("3", "매월 15일", "2026-09-20"));

        assertEquals(3, candidates.size());
        assertEquals(List.of(), proposed(candidates));
    }

    @Test
    @DisplayName("여러 자료에 같은 값이 있으면 하나로 합치고 가장 늦은 날짜와 그 출처를 쓴다")
    void mergesSameValueWithLatestDate() {
        List<Candidate> candidates = pickOne(
                fact("1", "매월 10일", "2026-12-01"),
                fact("2", "매월 15일", "2026-11-15"),
                fact("3", "매월 10일", null));

        assertEquals(List.of(1L, 2L), candidates.stream().map(Candidate::chunkId).toList());
        assertEquals(List.of("매월 10일"), proposed(candidates));
    }

    @Test
    @DisplayName("똑같은 값은 AI에 한 번만 보낸다. 거래처가 다르면 따로 보낸다")
    void sendsSameValueOnce() {
        List<DatedValue> values = latestPicker.toValues(List.of(
                fact("1", "매월 10일", null, "한빛상사"),
                fact("2", " 매월 10일 ", "2026-09-10", "한빛상사"),
                fact("3", "매월 10일", "2026-09-10", "대성유통")));

        assertEquals(List.of("2", "3"), values.stream().map(value -> value.value().valueId()).toList());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1", "1,2,2", "1,2,9"})
    @DisplayName("보낸 값이 빠지거나 겹치거나 없는 값이 오면 쓰지 않는다")
    void rejectsWrongValueIds(String valueIds) {
        List<DatedValue> values = latestPicker.toValues(
                List.of(fact("1", "매월 10일", null), fact("2", "매월 15일", null)));
        var groups = List.of(new Group("결제일", "", Arrays.asList(valueIds.split(","))));

        var error = assertThrows(MaterialProcessException.class, () -> latestPicker.pick(groups, values));

        assertEquals("AI_OUTPUT_INVALID", error.getCode());
        assertTrue(error.isRetryable());
    }

    // ---- 도우미 ----

    private List<Candidate> pickOne(DraftFact... facts) {
        List<DatedValue> values = latestPicker.toValues(List.of(facts));
        var group = new Group("결제일", "", values.stream().map(value -> value.value().valueId()).toList());

        return latestPicker.pick(List.of(group), values).getFirst().candidates();
    }

    private static List<String> proposed(List<Candidate> candidates) {
        return candidates.stream().filter(Candidate::proposed).map(Candidate::value).toList();
    }

    private static DraftFact fact(String id, String value, String decidedOn) {
        return fact(id, value, decidedOn, "한빛상사");
    }

    private static DraftFact fact(String id, String value, String decidedOn, String counterparty) {
        return new DraftFact(id, "11", "801", "결제일", value, decidedOn, Map.of("counterparty", counterparty),
                List.of(new Source(id, "계약서.pdf", "1쪽", null, "material")));
    }
}
