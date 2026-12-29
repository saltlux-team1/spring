package com.nagalge.domain.notification.entity;

import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;

import jakarta.persistence.*;

@Entity
@Table(name = "notifications")
public class Notification {
    // mail_status 값
    private static final String SCHEDULED = "scheduled";    // 예정
    private static final String SENT = "sent";              // 보냄
    private static final String FAILED = "failed";          // 실패

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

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

    @Column(name = "dedupe_key")
    public String key;
    @Convert(converter = IdConverter.class) public String companyId;
    @Convert(converter = IdConverter.class) public String memberId;
    @Convert(converter = IdConverter.class) @Column(name = "handover_id") public String caseId;
    @Convert(converter = IdConverter.class) public String invitationId;
    public String kind;
    public String email;
    public OffsetDateTime sendAt;
    @Column(name = "close_due_at") public OffsetDateTime due;
    public OffsetDateTime readAt;
    @Column(name = "next_mail_at") public OffsetDateTime nextAttempt;
    @Column(name = "mail_attempts") public int attempts;
    private String mailStatus;

    // 보낼 메일. 초대 메일은 링크가 들어가도록 서비스에서 본문을 바꾼다
    public Mail mail() {
        return SCHEDULED.equals(mailStatus) ? new Mail(email, kind, toText(), id()) : null;
    }

    private String toText() {
        return switch (kind) {
            case "approval_request" -> "승인 요청이 도착했습니다.";
            case "rejection" -> "인수인계서가 반려됐습니다.";
            case "published" -> "인수인계서가 공개됐습니다. 패키지는 준비되면 따로 알려 드려요.";
            case "inquiry" -> "새 문의가 도착했습니다.";
            case "package_ready" -> "워크플로우 패키지가 준비됐습니다.";
            case "package_failed" -> "워크플로우 패키지를 만들지 못했습니다.";
            case "knowledge_updated" -> "인수인계 지식이 업데이트됐습니다.";
            case "deletion_notice" -> due + " 종료 전에 패키지를 받으세요";
            case "closed" -> "인수인계 건이 종료됐습니다.";
            default -> "";
        };
    }

    public void finish(boolean sent) {
        mailStatus = sent ? SENT : FAILED;
        nextAttempt = null;
    }

    public record Mail(String to, String kind, String content, String deliveryId) {
        public Mail withContent(String content) {
            return new Mail(to, kind, content, deliveryId);
        }

        @Override
        public String toString() {
            return "Mail[" + kind + "]";
        }
    }

    public View view(boolean access) {
        // 반려 사유는 알림 표에 없다 (승인 요청본의 reject_reason에서 읽을 자리)
        return new View(
                id(),
                kind,
                access ? caseId : null,
                due,
                sendAt,
                null,
                readAt != null);
    }
}
