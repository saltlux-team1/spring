package com.nagalge.domain.handover.entity;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.global.config.IdConverter;

import java.time.OffsetDateTime;

import jakarta.persistence.*;

// 건 접근 권한 (TBL-009). 끝난 권한은 지우지 않고 끝난 시각과 이유를 남긴다
@Entity
@Table(name = "handover_access")
public class HandoverAccess {
    // 건에서 맡은 역할. 상급자는 Member.SUPERVISOR를 쓴다
    public static final String PREDECESSOR = "predecessor";                  // 퇴사하는 작성자
    public static final String ACTIVE_PREDECESSOR = "active_predecessor";    // 계속 다니는 작성자
    public static final String SUCCESSOR = "successor";                      // 후임자

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @ManyToOne(optional = false) private Handover handover;
    @ManyToOne(optional = false) public Member member;
    public String role;
    // 상급자(C)만 초대 없이 권한을 가진다
    @Convert(converter = IdConverter.class) private String invitationId;
    private OffsetDateTime endedAt;
    private String endReason;

    protected HandoverAccess() {}

    public HandoverAccess(Handover handover, Member member, String role, String invitationId) {
        this.companyId = handover.company.id();
        this.handover = handover;
        this.member = member;
        this.role = role;
        this.invitationId = invitationId;
    }

    public boolean isActive() {
        return endedAt == null;
    }

    public void end(OffsetDateTime now, String reason) {
        endedAt = now;
        endReason = reason;
    }

    // 건에서 작성자(A, A')는 한 자리를 같이 쓴다 (handover_access_one_role)
    public static String seat(String role) {
        return role.equals(PREDECESSOR) || role.equals(ACTIVE_PREDECESSOR) ? "writer" : role;
    }
}
