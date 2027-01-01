package com.nagalge.domain.inquiry.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** API-048 문의함과 문의 현황 응답 */
public class InquiryDto {

    public record Inquiries(
            int waitingCount,
            int answeredCount,
            List<InquiryItem> items             // 최신순. 문의가 없으면 빈 목록
    ) {}

    public record InquiryItem(
            String id,
            String messageId,                   // 문의를 보낸 베타봇 답
            String content,
            String status,                      // waiting, answered
            OffsetDateTime sentAt,
            String answer,                      // 답 대기면 null
            OffsetDateTime answeredAt           // 답 대기면 null
    ) {}
}
