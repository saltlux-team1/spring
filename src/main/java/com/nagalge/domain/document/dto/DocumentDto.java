package com.nagalge.domain.document.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** API-039 최신 승인본 보기 응답과 API-040에서 내려받는 파일 */
public class DocumentDto {

    public record Document(
            int versionNo,
            OffsetDateTime firstApprovedAt,     // 새 버전이 나와도 바뀌지 않는다
            boolean selfApproved,               // C가 작성하고 승인함
            OffsetDateTime closeDueAt,          // 종료일이 없는 평가 전용 건이면 null
            DocumentContent content
    ) {}

    public record DocumentContent(
            List<DocumentSection> sections,
            List<Object> qaPairs                // 완료된 문의의 질문과 답. 없으면 빈 목록
    ) {}

    public record DocumentSection(
            String name,
            List<DocumentItem> items
    ) {}

    public record DocumentItem(
            String questionId,
            String text,
            boolean required,
            String content,                     // 비워 둔 선택 문항이면 ""
            String sourceType,                  // 빈 항목이면 null
            boolean differsFromMaterial         // 작성자가 자료와 다르게 고쳤는지
    ) {}

    // 내려받을 파일
    public record DocumentFile(
            String fileName,
            String contentType,
            byte[] bytes
    ) {}
}
