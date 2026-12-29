package com.nagalge.domain.document.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

@Entity
@Table(name = "approval_requests")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ApprovalRequest {

    public static final String REQUESTED = "requested";     // 승인을 기다리는 중
    public static final String APPROVED = "approved";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long companyId;
    private Long handoverId;
    private int requestNo;          // 건 안의 요청 순서
    private String status;          // requested, approved, rejected, withdrawn
    private Long requestedBy;
    private OffsetDateTime requestedAt;
    private Long decidedBy;
    private OffsetDateTime decidedAt;   // 승인·반려 시각
    private String rejectReason;        // 반려 사유

    public void approve(Long memberId, OffsetDateTime now) {
        this.status = APPROVED;
        this.decidedBy = memberId;
        this.decidedAt = now;
    }
}
