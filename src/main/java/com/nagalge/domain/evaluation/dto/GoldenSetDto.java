package com.nagalge.domain.evaluation.dto;

public class GoldenSetDto {
    /**
     * 검증을 마친 문항 하나. 사실·정답 구간은 jsonb 에 넣을 JSON 문자열이다.
     */
    public record Row(String purpose, String question, String expectedAnswer,
                      String requiredFacts, String optionalFacts, String evidenceSpans) {}

    /** API-051 응답: 저장한 용도별 문항 수 */
    public record UploadResponse(int devCount, int testCount) {}
}
