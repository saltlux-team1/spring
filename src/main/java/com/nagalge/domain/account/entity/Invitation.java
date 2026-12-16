package com.nagalge.domain.account.entity;

import com.nagalge.domain.account.dto.AccountDto.Invite;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.OffsetDateTime;
import java.util.HexFormat;

public class Invitation {
    public final String id, email, role, caseId;
    public final Member.Company company;
    public final Member sender;
    public OffsetDateTime sent;
    public String state = "pending";
    private String digest;

    public Invitation(
            String id,
            String email,
            String role,
            String caseId,
            Member.Company company,
            Member sender) {
        this.id = id;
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

    public boolean matches(String hash) {
        return digest.equals(hash);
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
                id,
                email,
                role,
                state.equals("pending") && !now.isBefore(end) ? "expired" : state,
                caseId,
                sent,
                end,
                end);
    }
}
