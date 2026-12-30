package com.nagalge.domain.document.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.nagalge.domain.account.service.Sessions.CaseResult;

import java.time.OffsetDateTime;
import java.util.List;

/** API-033 승인 요청 응답, API-034 승인 요청본 보기 응답, API-036 승인 응답 */
public class ApprovalDto {

    public record Requested(
            @JsonIgnore String handoverId,                              // 재전송 기록을 건과 함께 지울 때만 쓴다
            RequestedCopy approvalRequest,
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 이미 요청 중이면 already_done
    ) implements CaseResult {

        @Override
        public String caseId() {

            return handoverId;
        }
    }

    public record CurrentRequest(
            RequestedCopy approvalRequest
    ) {}

    // 요청할 때 잠근 승인 요청본
    public record RequestedCopy(
            String id,
            int requestNo,                  // 건 안의 요청 순서
            String status,
            OffsetDateTime requestedAt,
            String requestedByRole,
            RequestedContent content,
            String rejectReason,            // 반려가 아니면 null
            OffsetDateTime decidedAt        // 아직 결정하지 않았으면 null
    ) {}

    public record RequestedContent(
            List<RequestedSection> sections,
            List<Object> qaPairs            // 지금은 항상 빈 목록
    ) {}

    public record RequestedSection(
            String name,
            List<RequestedItem> items
    ) {}

    public record RequestedItem(
            String questionId,
            String text,
            boolean required,
            String content,                 // 비워 둔 선택 문항이면 ""
            String sourceType,              // 빈 항목이면 null
            List<RequestedSource> sources,
            boolean differsFromMaterial     // 작성자가 자료와 다르게 고쳤는지
    ) {}

    // 요청 당시의 출처. 자료 조각 번호는 화면에 내보내지 않는다
    public record RequestedSource(
            String fileName,
            String location,
            OffsetDateTime fileDatedAt      // 파일 날짜를 모르면 null
    ) {}

    public record Approved(
            @JsonIgnore String handoverId,                              // 재전송 기록을 건과 함께 지울 때만 쓴다
            String handoverStatus,
            int documentVersionNo,
            OffsetDateTime firstApprovedAt,
            boolean selfApproved,                                       // C가 작성하고 승인함
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 이미 승인한 요청이면 already_done
    ) implements CaseResult {

        @Override
        public String caseId() {

            return handoverId;
        }
    }
}
