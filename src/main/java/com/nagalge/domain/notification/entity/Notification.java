package com.nagalge.domain.notification.entity;

import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;

import jakarta.persistence.*;

@Entity
@Table(name = "notifications")
public class Notification {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Version private Long version;

    protected Notification() {}

    public String id() {
        return id.toString();
    }

    public record View(
            String id,
            String kind,
            String handoverId,
            OffsetDateTime closeDueAt,
            OffsetDateTime createdAt,
            String rejectReason,
            boolean isRead) {}

    @Column(name = "event_key")
    public String key;
    @Convert(converter = IdConverter.class) public String memberId;
    @Convert(converter = IdConverter.class) public String caseId;
    public String kind;
    public OffsetDateTime sendAt, due;
    private String reason;
    public OffsetDateTime readAt, nextAttempt;
    public int attempts;
    private String recipient, content, deliveryId;

    public Mail mail() {
        return deliveryId == null ? null : new Mail(recipient, kind, content, deliveryId);
    }

    public void finish() {
        recipient = content = deliveryId = null;
    }

    public record Mail(String to, String kind, String content, String deliveryId) {
        @Override
        public String toString() {
            return "Mail[" + kind + "]";
        }
    }

    public View view(boolean access) {
        return new View(
                id(),
                kind,
                access ? caseId : null,
                due,
                sendAt,
                access ? reason : null,
                readAt != null);
    }
}
