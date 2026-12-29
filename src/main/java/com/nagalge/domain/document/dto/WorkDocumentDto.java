package com.nagalge.domain.document.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.OffsetDateTime;
import java.util.List;

// API-029 작업본 보기 응답, API-030 작업본 항목 고치기 요청·응답
public class WorkDocumentDto {

    private static final int CONTENT_MAX_LENGTH = 2000;    // 항목 하나에 쓸 수 있는 글자 수

    // 최상위 응답
    @Getter
    @AllArgsConstructor
    public static class WorkDocument {
        private String draftStatus;          // 초안 진행 단계 (생성 중, 실패, ready. 철자는 와이어프레임 보고 확정)
        private boolean locked;              // 승인 요청 중이면 true
        private int emptyRequiredCount;      // 빈 필수 항목 수. 초안 전이면 필수 문항 전체 수
        private Rejection lastRejection;     // 가장 최근 반려. 반려된 적 없으면 null
        private List<Section> sections;      // 양식 섹션 순서. 초안 전이면 빈 리스트
    }

    // 가장 최근 반려
    @Getter
    @AllArgsConstructor
    public static class Rejection {
        private String reason;               // 반려 사유
        private OffsetDateTime rejectedAt;   // 반려한 시각
    }

    // 양식의 섹션 하나
    @Getter
    @AllArgsConstructor
    public static class Section {
        private String name;                 // 섹션 이름
        private List<Item> items;            // 문항 순서대로
    }

    // 작업본 항목 하나 (문항 하나의 답)
    @Getter
    @AllArgsConstructor
    public static class Item {
        private String workItemId;           // 작업본 항목 번호
        private String questionId;           // 건 양식 문항 번호
        private String text;                 // 문항 문구
        private boolean required;            // 필수 문항인지
        private String content;              // 지금 작업본 내용. 비어 있으면 ""
        private String sourceType;           // 내용을 누가 썼는지 ("member" 등). 빈 항목이면 null
        private List<Source> sources;        // 출처 파일 목록
        private String materialValue;        // '자료와 다름'일 때 자료 쪽 값. 없으면 null
        private int lockVersion;             // 고치기(API-030) 때 그대로 돌려받아 충돌 확인
        private OffsetDateTime updatedAt;    // 마지막으로 바뀐 시각
    }

    // 출처 파일 하나 (원문 내용은 절대 넣지 않음)
    @Getter
    @AllArgsConstructor
    public static class Source {
        private String fileName;             // 파일 이름
        private String location;             // 파일 안의 위치
        private OffsetDateTime fileDatedAt;  // 파일 날짜
    }

    // API-030 요청
    public record UpdateItem(
            @NotNull @Size(max = CONTENT_MAX_LENGTH) String content,    // 빈 글("")은 허용. 빈칸으로 돌림
            @NotNull @PositiveOrZero Integer lockVersion                // 화면을 열 때 받은 값 그대로
    ) {}

    // API-030 응답
    public record UpdatedItem(
            Item workItem,
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 같은 글이라 바뀐 게 없으면 already_done
    ) {}
}
