package com.nagalge.domain.knowledge.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;

public class EvidenceDto {
    private static final String ID = "[1-9][0-9]{0,18}";

    public record Scope(
            @NotNull @Pattern(regexp = ID) String companyId,    // 회사
            @NotNull @Pattern(regexp = ID) String handoverId    // 건
    ) {
    }

    public record Request(
            @NotNull @Valid Scope scope,
            @NotBlank String conversationId,
            @NotBlank String queryText,
            @NotNull @Size(min = 3072, max = 3072) List<@NotNull Float> queryVector,
            @Positive @Max(20) Integer limit
    ) {

        public int limitOrDefault() {
            return limit == null ? 20 : limit;
        }
    }

    public record Candidate(
            String evidence,  // 조각 ID (chunks.id)
            String text,      // 가린 본문 (chunks.content)
            String source,    // 파일명·위치 (자료 이름 + chunks.location)
            double score,      // 1 - 코사인 거리
            String docId,
            Integer startChar,
            Integer endChar
    ) {}

    public record Response(List<Candidate> candidates) {}
}


