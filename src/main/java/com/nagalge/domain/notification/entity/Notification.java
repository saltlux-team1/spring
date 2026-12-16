package com.nagalge.domain.notification.entity;

import java.time.OffsetDateTime;

public class Notification {
    public record View(
            String id,
            String kind,
            String handoverId,
            OffsetDateTime closeDueAt,
            OffsetDateTime createdAt,
            String rejectReason,
            boolean isRead) {}

    public final String key, memberId, caseId, kind, id;
    public final OffsetDateTime sendAt, due;
    private final String reason;
    public OffsetDateTime readAt, nextAttempt;
    public int attempts;
    public Mail mail;

    public record Mail(String to, String kind, String content, String deliveryId) {
        @Override
        public String toString() {
            return "Mail[" + kind + "]";
        }
    }

    public Notification(
            String key,
            String id,
            String memberId,
            String caseId,
            String kind,
            OffsetDateTime sendAt,
            OffsetDateTime due,
            String reason,
            Mail mail) {
        this.key = key;
        this.id = id;
        this.memberId = memberId;
        this.caseId = caseId;
        this.kind = kind;
        this.sendAt = sendAt;
        this.nextAttempt = sendAt;
        this.due = due;
        this.reason = reason;
        this.mail = mail;
    }

    public View view(boolean access) {
        return new View(
                id,
                kind,
                access ? caseId : null,
                due,
                sendAt,
                access ? reason : null,
                readAt != null);
    }
}
