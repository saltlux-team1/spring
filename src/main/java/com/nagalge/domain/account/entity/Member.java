package com.nagalge.domain.account.entity;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.global.exception.BusinessException;

import java.util.*;

public class Member {
    public record Company(String id, String name) {}

    public final String id, email;
    public final Company company;
    private final String hash;
    private final Set<String> roles = new LinkedHashSet<>();
    private boolean ended;

    public Member(String id, String email, Company company, String hash) {
        this.id = id;
        this.email = email;
        this.company = company;
        this.hash = hash;
    }

    public boolean matches(String password) {
        return Password.verify(password, hash);
    }

    public boolean has(String role) {
        return !ended && roles.contains(role);
    }

    public void require(String role) {
        if (!has(role)) throw new BusinessException(FORBIDDEN);
    }

    public boolean grant(String role) {
        if (ended) throw new BusinessException(INVITATION_UNUSABLE);
        return roles.add(role);
    }

    public boolean ended() {
        return ended;
    }

    public void endAccess() {
        ended = true;
        roles.clear();
    }

    public List<String> menus() {
        return List.copyOf(roles);
    }
}
