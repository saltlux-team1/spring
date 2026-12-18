package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.Item;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;

class GoldenQuestionItemTest {
    private final ObjectMapper json = new ObjectMapper();

    private GoldenQuestion question(String requiredFacts, String spans, OffsetDateTime updatedAt) {
        GoldenQuestion q = new GoldenQuestion("test", "월말 정산 마감일은?", "매월 마지막 영업일 오후 6시",
                requiredFacts, "[]", spans, updatedAt);
        ReflectionTestUtils.setField(q, "id", 1201L);
        return q;
    }

    @Test
    @DisplayName("저장한 JSON 을 배열 그대로, 시각은 KST 로, 정답 구간은 evidence_spans 로 내보낸다")
    void item() {
        GoldenQuestion q = question("[\"매월 마지막 영업일\", \"오후 6시\"]",
                "[{\"doc_id\": \"4101\", \"start_char\": 120, \"end_char\": 155}]",
                OffsetDateTime.parse("2026-12-14T01:00:00Z"));

        JsonNode out = json.valueToTree(Item.of(q, json));

        assertThat(out.get("id").asString()).isEqualTo("1201");
        assertThat(out.get("requiredFacts").toString()).isEqualTo("[\"매월 마지막 영업일\",\"오후 6시\"]");
        assertThat(out.get("optionalFacts").isArray()).isTrue();
        assertThat(out.get("optionalFacts").size()).isZero();
        assertThat(out.get("evidence_spans").get(0).get("start_char").asInt()).isEqualTo(120);
        assertThat(out.has("evidenceSpans")).isFalse();
        assertThat(out.get("updatedAt").asString()).isEqualTo("2026-12-14T10:00:00+09:00");
    }

    @Test
    @DisplayName("필수 사실이 없는 이전 문항은 requiredFacts 가 null 이다")
    void legacy() {
        JsonNode out = json.valueToTree(Item.of(question(null, null, OffsetDateTime.now()), json));

        assertThat(out.get("requiredFacts").isNull()).isTrue();
        assertThat(out.get("evidence_spans").isNull()).isTrue();
    }
}
