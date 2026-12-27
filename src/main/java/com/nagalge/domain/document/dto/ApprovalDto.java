package com.nagalge.domain.document.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.nagalge.domain.account.service.Sessions.CaseResult;

import java.time.OffsetDateTime;

// API-036 승인 응답
public class ApprovalDto {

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
