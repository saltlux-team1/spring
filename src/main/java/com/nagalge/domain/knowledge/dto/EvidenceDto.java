package com.nagalge.domain.knowledge.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.nagalge.global.response.ErrorResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.LocalDate;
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

    /* approved_item의 ID는 승인본에 들어 있는 건 양식 문항의 ID다. */
    public enum EvidenceKind {
        chunk, approved_item
    }

    /* 출처 종류. material = 자료, approved = 승인본 */
    public enum SourceKind {
        material, approved
    }

    public record EvidenceRef(
            EvidenceKind kind,
            String id         // chunk 면 chunks.id
    ) {}

    public record Source(
            SourceKind kind,
            String fileName,  // 자료 파일 이름 (handover_materials.file_name), 승인본이면 null
            String location,  // 파일 안의 위치 (chunks.location), 승인본이면 null
            LocalDate date    // 자료 날짜 (handover_materials.file_dated_at), 모르면 null
    ) {}

    public record Candidate(
            EvidenceRef evidence,
            String text,      // 가린 본문 (chunks.content)
            Source source,
            double score,     // BM25 점수. 높을수록 관련 있고 상한은 없다
            // 검색 평가용 위치 (EVAL-001, Recall@5 등). 명세 예시에는 없는 추가 필드
            String docId,
            Integer startChar,
            Integer endChar
    ) {}

    public record Response(List<Candidate> candidates) {}

    /* 공통 오류 응답에 retryable 필드만 더한다 */
    public record Error(
            @JsonUnwrapped ErrorResponse error,
            boolean retryable   // 같은 요청을 다시 보내면 될 수 있는지
    ) {}
}
