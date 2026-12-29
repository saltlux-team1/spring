package com.nagalge.domain.evidence.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.nagalge.global.response.ErrorResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.LocalDate;
import java.util.List;

/** 근거 찾기 (IAPI-012) 요청과 응답. AI 서버  ←── EvidenceDto ──→  Spring */
public class EvidenceDto {
    // 1 이상의 정수를 문자열로 받는다
    private static final String ID = "[1-9][0-9]{0,18}";
    private static final int VECTOR_SIZE = 3072;    // 임베딩 차원. chunks.embedding 과 같아야 한다
    private static final int MAX_LIMIT = 20;

    /** 근거를 찾을 회사와 건. X-Run-Scope 의 범위와 같아야 한다 */
    public record Scope(
            @NotNull @Pattern(regexp = ID) String companyId,    // 회사
            @NotNull @Pattern(regexp = ID) String handoverId    // 건
    ) {}

    /** 근거 찾기 요청. 지금은 queryText 로만 찾고 queryVector 는 벡터 검색을 쓸 때를 위해 받는다 */
    public record FindEvidence(
            @NotNull @Valid Scope scope,
            @NotBlank String conversationId,
            @NotBlank String queryText,
            @NotNull @Size(min = VECTOR_SIZE, max = VECTOR_SIZE) List<@NotNull Float> queryVector,
            @Positive @Max(MAX_LIMIT) Integer limit     // 보내지 않으면 20
    ) {

        public int limitOrDefault() {

            return limit == null ? MAX_LIMIT : limit;
        }
    }

    /* approved_item의 ID는 승인본에 들어 있는 건 양식 문항의 ID다. */
    public enum EvidenceKind {
        chunk, approved_item
    }

    /** 출처 종류. material = 자료, approved = 승인본 */
    public enum SourceKind {
        material, approved
    }

    /** 근거를 가리키는 값. 베타봇 답의 근거로도 저장한다 */
    public record EvidenceRef(
            EvidenceKind kind,
            String id         // chunk 면 chunks.id
    ) {}

    /** 근거가 나온 곳 */
    public record Source(
            SourceKind kind,
            String fileName,  // 자료 파일 이름 (handover_materials.file_name), 승인본이면 null
            String location,  // 파일 안의 위치 (chunks.location), 승인본이면 null
            LocalDate date    // 자료 날짜 (handover_materials.file_dated_at), 모르면 null
    ) {}

    /** 찾은 근거 하나 */
    public record Candidate(
            EvidenceRef evidence,
            String text,      // 가린 본문 (chunks.content)
            Source source,
            double score,     // BM25 점수. 높을수록 관련 있고 상한은 없다
            // 검색 평가용 위치 (EVAL-001, Recall@5 등). 명세 예시에는 없는 추가 필드
            String docId,         // 승인본 항목이거나 조각에 값이 없으면 null
            Integer startChar,    // docId 와 같다
            Integer endChar       // docId 와 같다
    ) {}

    /** 근거 찾기 응답. 점수가 높은 순이고, 못 찾으면 빈 목록이다 */
    public record FoundEvidence(List<Candidate> candidates) {}

    /** 공통 오류 응답에 retryable 필드만 더한다 */
    public record Failure(
            @JsonUnwrapped ErrorResponse error,
            boolean retryable   // 같은 요청을 다시 보내면 될 수 있는지
    ) {}
}
