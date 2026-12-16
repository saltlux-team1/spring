package com.nagalge.domain.audit.entity;

import java.time.OffsetDateTime;

public record AuditLog(
        String id,
        OffsetDateTime occurredAt,
        String companyId,
        String actorMemberId,
        String actorEmail,
        String action,
        String handoverId,
        String targetType,
        String targetId) {}
