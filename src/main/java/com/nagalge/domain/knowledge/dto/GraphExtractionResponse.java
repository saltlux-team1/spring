package com.nagalge.domain.knowledge.dto;

import java.util.List;
import java.util.Map;

public record GraphExtractionResponse(
        List<Fact> facts,
        List<Map<String, Object>> aiCalls
) {
    public record Fact(
            String questionId,
            String item,
            String value,
            String decidedOn,
            Map<String, Object> metadata,
            List<String> sourceChunkIds
    ) {
    }
}