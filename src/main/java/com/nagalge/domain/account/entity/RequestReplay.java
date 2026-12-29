package com.nagalge.domain.account.entity;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import java.util.UUID;
import com.nagalge.global.config.IdConverter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

// 같은 Idempotency-Key로 다시 온 요청에 처음 응답을 그대로 돌려주기 위한 기록 (TBL-033)
@Entity
@Table(name = "request_replays")
public class RequestReplay {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @Convert(converter = IdConverter.class) private String memberId;
    private String api;
    private UUID requestKey;
    private String requestHash;
    private int responseStatus;
    // {"handoverId": 건 번호 또는 null, "body": 첫 응답}
    @JdbcTypeCode(SqlTypes.JSON) private String responseRef;
    private OffsetDateTime createdAt;
    private OffsetDateTime expiresAt;

    protected RequestReplay() {}

    public RequestReplay(String companyId, String memberId, String api, UUID requestKey,
                         String requestHash, String responseRef, OffsetDateTime now) {
        this.companyId = companyId;
        this.memberId = memberId;
        this.api = api;
        this.requestKey = requestKey;
        this.requestHash = requestHash;
        this.responseStatus = 200;
        this.responseRef = responseRef;
        this.createdAt = now;
        this.expiresAt = now.plusHours(24);
    }

    public String fingerprint() { return requestHash; }
    public String response() { return responseRef; }
    public boolean isActive(OffsetDateTime now) { return now.isBefore(expiresAt); }
}
