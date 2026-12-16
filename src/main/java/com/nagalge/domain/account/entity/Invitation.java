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
    @Version private Long version;

    protected Invitation() {}

    public String id() {
        return id.toString();
    }

    public String email, role;
    @Convert(converter = IdConverter.class) public String caseId;
    @ManyToOne public Member.Company company;
    @ManyToOne public Member sender;
    public OffsetDateTime sent;
    public String state = "pending";
    private String digest;

    public Invitation(
            String email,
            String role,
            String caseId,
            Member.Company company,
            Member sender) {
        this.email = email;
        this.role = role;
        this.caseId = caseId;
        this.company = company;
        this.sender = sender;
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

    public String renew(OffsetDateTime now) {
        sent = now;
        state = "pending";
        String token = Password.token();
        digest = digest(token);
        return token;
    }

    public Invite view(OffsetDateTime now) {
        var end = sent.plusDays(1);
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
