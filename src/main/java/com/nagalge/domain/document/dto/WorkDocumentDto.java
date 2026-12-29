package com.nagalge.domain.document.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

/** API-029 작업본 보기 응답, API-030 작업본 항목 고치기 요청·응답 */
public class WorkDocumentDto {

    private static final int CONTENT_MAX_LENGTH = 2000;    // 항목 하나에 쓸 수 있는 글자 수

    /** API-029 응답 */
    public record WorkDocument(
            String draftStatus,                 // not_started, generating, ready, failed
            boolean locked,                     // 승인 요청 중이면 true
            int emptyRequiredCount,             // 빈 필수 항목 수. 초안 전이면 필수 문항 전체 수
            Rejection lastRejection,            // 가장 최근 반려. 반려된 적 없으면 null
            List<Section> sections              // 양식 섹션 순서. 초안 전이면 빈 목록
    ) {}

    public record Rejection(
            String reason,
            OffsetDateTime rejectedAt
    ) {}

    public record Section(
            String name,
            List<Item> items                    // 문항 순서
    ) {}

    /** 작업본 항목 하나 (문항 하나의 답) */
    public record Item(
            String workItemId,
            String questionId,
            String text,                        // 문항 문구
            boolean required,
            String content,                     // 비어 있으면 ""
            String sourceType,                  // material, member. 빈 항목이면 null
            List<Source> sources,
            String materialValue,               // '자료와 다름'일 때 자료 쪽 값. 없으면 null
            int lockVersion,                    // 고칠 때(API-030) 그대로 돌려받아 충돌을 확인한다
            OffsetDateTime updatedAt
    ) {}

    /** 출처 파일 하나. 원문 내용은 넣지 않는다 */
    public record Source(
            String fileName,
            String location,                    // 파일 안의 위치
            OffsetDateTime fileDatedAt          // 파일 날짜를 모르면 null
    ) {}

    /** API-030 요청 */
    public record UpdateItem(
            @NotNull @Size(max = CONTENT_MAX_LENGTH) String content,    // 빈 글("")은 허용. 빈칸으로 돌림
            @NotNull @PositiveOrZero Integer lockVersion                // 화면을 열 때 받은 값 그대로
    ) {}

    /** API-030 응답 */
    public record UpdatedItem(
            Item workItem,
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 같은 글이라 바뀐 게 없으면 already_done
    ) {}
}
