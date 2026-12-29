package com.nagalge.domain.knowledge.dto;

import java.util.List;
import java.util.Map;

/** IAPI-002가 반환하는 추출 결과와 AI 호출 기록이다. */
public record GraphExtractionResponse(
        List<Fact> facts,
        List<Map<String, Object>> aiCalls
) {
    public record Fact(
            String questionId,
            String item,
            String value,
            String decidedOn, // 결정일을 찾지 못했으면 null
            Map<String, Object> metadata,
            List<String> sourceChunkIds
    ) {
    }
}
