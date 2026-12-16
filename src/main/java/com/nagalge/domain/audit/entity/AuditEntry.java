package com.nagalge.domain.audit.entity;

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
    @Convert(converter = IdConverter.class) private String actorMemberId;
    @Convert(converter = IdConverter.class) private String handoverId;
    private String actorEmail, action, targetType, targetId;

    protected AuditEntry() {}

    public AuditEntry(OffsetDateTime occurredAt, String companyId, String actorMemberId,
            String actorEmail, String action, String handoverId, String targetType, String targetId, java.util.UUID requestKey) {
        this.requestKey = requestKey;
        this.occurredAt = occurredAt;
        this.companyId = companyId;
        this.actorMemberId = actorMemberId;
        this.actorEmail = actorEmail;
        this.action = action;
        this.handoverId = handoverId;
        this.targetType = targetType;
        this.targetId = targetId;
    }

    public AuditLog view() {
        return new AuditLog(id.toString(), occurredAt, companyId, actorMemberId, actorEmail,
                action, handoverId, targetType, targetId);
    }
}
