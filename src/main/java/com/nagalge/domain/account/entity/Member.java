package com.nagalge.domain.account.entity;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.global.exception.BusinessException;

import java.time.OffsetDateTime;
import java.util.*;

import jakarta.persistence.*;

@Entity
@Table(name = "members")
public class Member {
    // 회원 역할
    public static final String SUPER_ADMIN = "super_admin";
    public static final String COMPANY_ADMIN = "company_admin";
    public static final String SUPERVISOR = "supervisor";    // 건에서도 같은 이름을 쓴다 (handover_access.role)

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    protected Member() {}

    public String id() {
        return id.toString();
    }

    @Entity(name = "Company")
    @Table(name = "companies")
    public static class Company {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        private Long id;
        private String name;
        private UUID requestKey;

        protected Company() {}

        public Company(String name) {
            this(name, UUID.randomUUID());
        }

        public Company(String name, UUID requestKey) {
            this.name = name;
            this.requestKey = requestKey;
        }

        public String id() { return id.toString(); }
        public String name() { return name; }
    }

    public String email;
    @ManyToOne public Company company;
    @Column(name = "password_hash") private String hash;
    // 회사가 없는 계정은 슈퍼어드민이다 (members_company_or_super)
    @Column(name = "is_super_admin") private boolean superAdmin;
    @Column(name = "is_company_admin") private boolean companyAdmin;
    @Column(name = "is_supervisor") private boolean supervisor;
    @Column(name = "company_access_ended_at") private OffsetDateTime endedAt;

    public Member(String email, Company company, String hash) {
        this.email = email;
        this.company = company;
        this.hash = hash;
        this.superAdmin = company == null;
    }

    public String passwordHash() {
        return hash;
    }

    public boolean has(String role) {
        return !isEnded() && menus().contains(role);
    }

    public void checkRole(String role) {
        if (!has(role)) throw new BusinessException(FORBIDDEN);
    }

    public boolean grant(String role) {
        if (isEnded()) throw new BusinessException(INVITATION_UNUSABLE);
        if (menus().contains(role)) return false;
        switch (role) {
            case SUPER_ADMIN -> throw new IllegalArgumentException("슈퍼어드민은 회사 없이 만든다");
            case COMPANY_ADMIN -> companyAdmin = true;
            case SUPERVISOR -> supervisor = true;
            default -> throw new IllegalArgumentException(role);
        }
        return true;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof Member member && id != null && id.equals(member.id);
    }

    @Override
    public int hashCode() { return Member.class.hashCode(); }

    public boolean isEnded() {
        return endedAt != null;
    }

    public void endAccess(OffsetDateTime now) {
        if (endedAt == null) endedAt = now;
        companyAdmin = false;
        supervisor = false;
    }

    public List<String> menus() {
        var roles = new ArrayList<String>();
        if (superAdmin) roles.add(SUPER_ADMIN);
        if (companyAdmin) roles.add(COMPANY_ADMIN);
        if (supervisor) roles.add(SUPERVISOR);
        return List.copyOf(roles);
    }
}
