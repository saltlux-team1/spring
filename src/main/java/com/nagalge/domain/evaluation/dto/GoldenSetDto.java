package com.nagalge.domain.evaluation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 골든셋 API (API-051~054)의 요청과 응답. 화면  ←── GoldenSetDto ──→  GoldenSetController */
public class GoldenSetDto {
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    /**
     * 검증을 마친 문항 하나. 사실·정답 구간은 jsonb 에 넣을 JSON 문자열이다.
     */
    public record Row(
            String purpose,
            String question,
            String expectedAnswer,
            String requiredFacts,
            String optionalFacts,
            String evidenceSpans
    ) {}

    /** API-053 요청 본문 모양 (Swagger 문서용). 값은 GoldenSetParser 가 검증한다 */
    public record EditRequest(
            String question,
            String expectedAnswer,
            List<String> requiredFacts,
            List<String> optionalFacts,
            @JsonProperty("evidence_spans") List<Span> evidenceSpans,
            OffsetDateTime baseUpdatedAt
    ) {}

    /** 정답 구간 하나 (Swagger 문서용) */
    public record Span(
            @JsonProperty("doc_id") String docId,
            @JsonProperty("start_char") int startChar,
            @JsonProperty("end_char") int endChar
    ) {}

    /** API-053 응답: 고친 문항 */
    public record EditResponse(Item goldenQuestion) {}

    /** 검증을 마친 API-053 수정 내용. baseUpdatedAt 은 고치기 전에 읽은 마지막 변경 시각이다 */
    public record Edit(
            String question,
            String expectedAnswer,
            String requiredFacts,
            String optionalFacts,
            String evidenceSpans,
            OffsetDateTime baseUpdatedAt
    ) {}

    /** API-051 응답: 저장한 용도별 문항 수 */
    public record UploadResponse(
            int devCount,
            int testCount
    ) {}

    /** API-052 응답: 용도별 전체 문항 수와 (용도로 좁힌) 문항 목록 */
    public record ListResponse(
            long devCount,
            long testCount,
            List<Item> items
    ) {}

    /**
     * API-052·053 문항 하나. 사실·정답 구간은 저장한 JSON 그대로 내보낸다.
     * 필수 사실이 등록되지 않은 이전 문항은 requiredFacts 가 null 이다.
     */
    public record Item(
            String id,
            String purpose,
            String question,
            String expectedAnswer,
            JsonNode requiredFacts,
            JsonNode optionalFacts,
            @JsonProperty("evidence_spans") JsonNode evidenceSpans,
            OffsetDateTime updatedAt
    ) {

        public static Item of(GoldenQuestion goldenQuestion, ObjectMapper objectMapper) {
            OffsetDateTime updatedAt = goldenQuestion.getUpdatedAt();

            return new Item(
                    goldenQuestion.getId().toString(),
                    goldenQuestion.getPurpose(),
                    goldenQuestion.getQuestion(),
                    goldenQuestion.getExpectedAnswer(),
                    toJson(objectMapper, goldenQuestion.getRequiredFacts()),
                    toJson(objectMapper, goldenQuestion.getOptionalFacts()),
                    toJson(objectMapper, goldenQuestion.getEvidenceSpans()),
                    updatedAt == null ? null : updatedAt.withOffsetSameInstant(KST));
        }

        private static JsonNode toJson(ObjectMapper objectMapper, String raw) {
            return raw == null ? null : objectMapper.readTree(raw);
        }
    }
}
