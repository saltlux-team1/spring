package com.nagalge.domain.knowledge.dto;

import java.util.List;
import java.util.Objects;

/** IAPI-002에 보내는 자료 조각과 문항이다. */
public record GraphExtractionRequest(
        Scope scope,
        String materialId,
        List<Chunk> chunks,
        List<Question> questions
) {
    public GraphExtractionRequest {
        Objects.requireNonNull(scope, "scope");
        requireId(materialId, "materialId");
        chunks = List.copyOf(chunks);
        questions = List.copyOf(questions);
    }

    public record Scope(
            String companyId,
            String handoverId
    ) {
        public Scope {
            requireId(companyId, "companyId");
            requireId(handoverId, "handoverId");
        }
    }

    public record Chunk(
            String chunkId,
            String text,
            String location
    ) {
        public Chunk {
            requireId(chunkId, "chunkId");
            requireText(text, "text");
            requireText(location, "location");
        }
    }

    public record Question(
            String questionId,
            String section, // 소속 구역이 없으면 null
            String name,
            boolean required
    ) {
        public Question {
            requireId(questionId, "questionId");
            requireText(name, "name");
        }
    }

    private static void requireId(String id, String field) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}") || Long.parseLong(id) <= 0) {
            throw new IllegalArgumentException(field + " must be a positive bigint ID");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
