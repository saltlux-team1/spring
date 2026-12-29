package com.nagalge.domain.audit.entity;

import com.nagalge.domain.account.entity.Member;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;

@Entity
@Table(name = "audit_logs")
public class AuditEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private OffsetDateTime occurredAt;
    private java.util.UUID requestKey;
    @Convert(converter = IdConverter.class) private String companyId;
    // 행위자 이메일 칸이 없어 계정에서 읽는다
    @ManyToOne @JoinColumn(name = "actor_member_id") private Member actor;
    @Convert(converter = IdConverter.class) private String handoverId;
    @Convert(converter = IdConverter.class) private String targetId;
    private String action;
    private String targetType;

    protected AuditEntry() {}

    public AuditEntry(OffsetDateTime occurredAt, String companyId, Member actor,
            String action, String handoverId, String targetType, String targetId, java.util.UUID requestKey) {
        this.requestKey = requestKey;
        this.occurredAt = occurredAt;
        this.companyId = companyId;
        this.actor = actor;
        this.action = action;
        this.handoverId = handoverId;
        this.targetType = targetType;
        this.targetId = targetId;
    }

    public AuditLog view() {
        return new AuditLog(id.toString(), occurredAt, companyId, actor == null ? null : actor.id(),
                actor == null ? null : actor.email, action, handoverId, targetType, targetId);
    }
}
