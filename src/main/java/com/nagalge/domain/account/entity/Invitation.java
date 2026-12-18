package com.nagalge.domain.account.entity;

import com.nagalge.domain.account.dto.AccountDto.Invite;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;
import java.util.HexFormat;

import jakarta.persistence.*;

@Entity
@Table(name = "invitations")
public class Invitation {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    protected Invitation() {}

    public String id() {
        return id.toString();
    }

    public String email, role;
    @Convert(converter = IdConverter.class) @Column(name = "handover_id") public String caseId;
    @ManyToOne public Member.Company company;
    @ManyToOne @JoinColumn(name = "invited_by") public Member sender;
    @Column(name = "sent_at") public OffsetDateTime sent;
    private OffsetDateTime expiresAt;
    @Column(name = "status") public String state = "pending";
    @Column(name = "token_hash") private String digest;
    private OffsetDateTime acceptedAt;
    @Convert(converter = IdConverter.class) private String acceptedMemberId;

    public Invitation(
            String email,
            String role,
            String caseId,
            Member.Company company,
            Member sender,
            OffsetDateTime now) {
        this.email = email;
        this.role = role;
        this.caseId = caseId;
        this.company = company;
        this.sender = sender;
        renew(now);
        // 번호가 생기기 전 임시 값. send에서 실제 토큰의 해시로 바꾼다
        digest = digest(Password.token());
    }

    public static String digest(String raw) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // 보낸 시각을 새로 잡는다. 만료는 보낸 뒤 24시간 (invitations_expiry)
    public void renew(OffsetDateTime now) {
        sent = now;
        expiresAt = now.plusHours(24);
        state = "pending";
    }

    // 링크 토큰은 저장하지 않고 해시만 둔다
    public void seal(String token) {
        digest = digest(token);
    }

    public void accept(Member member, OffsetDateTime now) {
        state = "accepted";
        acceptedAt = now;
        acceptedMemberId = member.id();
    }

    public Invite view(OffsetDateTime now) {
        var end = expiresAt;
        return new Invite(
                id(),
                email,
                role,
                state.equals("pending") && !now.isBefore(end) ? "expired" : state,
                caseId,
                sent,
                end,
                end);
    }
}
