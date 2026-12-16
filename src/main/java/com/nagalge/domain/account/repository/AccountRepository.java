package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

@Repository
public class AccountRepository {
    private final Map<String, Member> members = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    public AccountRepository(
            @Value("${nagalge.admin.email:}") String email,
            @Value("${nagalge.admin.password:}") String password) {
        if (!email.isBlank() && !password.isBlank())
            create(email, null, password).grant("super_admin");
    }

    public String next() {
        return Long.toString(sequence.incrementAndGet());
    }

    public Member find(String email) {
        return members.get(email.toLowerCase(Locale.ROOT));
    }

    public Member create(String email, Member.Company company, String password) {
        Member member = prepare(email, company, password);
        save(member);
        return member;
    }

    public Member prepare(String email, Member.Company company, String password) {
        return new Member(next(), email.toLowerCase(Locale.ROOT), company, Password.hash(password));
    }

    public void save(Member member) {
        if (members.putIfAbsent(member.email, member) != null)
            throw new IllegalStateException("Duplicate member");
    }
}
