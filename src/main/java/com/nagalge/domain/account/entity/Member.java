package com.nagalge.domain.account.entity;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.global.exception.BusinessException;

import java.util.*;

import jakarta.persistence.*;

@Entity
@Table(name = "members")
public class Member {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Version private Long version;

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

        protected Company() {}

        public Company(String name) {
            this.name = name;
        }

        public String id() { return id.toString(); }
        public String name() { return name; }
    }

    public String email;
    @ManyToOne public Company company;
    private String hash;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "member_roles", joinColumns = @JoinColumn(name = "member_id"))
    @Column(name = "role")
    @OrderColumn(name = "position")
    private List<String> roles = new ArrayList<>();
    private boolean ended;

    public Member(String email, Company company, String hash) {
        this.email = email;
        this.company = company;
        this.hash = hash;
    }

    public String passwordHash() {
        return hash;
    }

    public boolean has(String role) {
        return !ended && roles.contains(role);
    }

    public void require(String role) {
        if (!has(role)) throw new BusinessException(FORBIDDEN);
    }

    public boolean grant(String role) {
        if (ended) throw new BusinessException(INVITATION_UNUSABLE);
        return !roles.contains(role) && roles.add(role);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof Member m && id != null && id.equals(m.id);
    }

    @Override
    public int hashCode() { return Member.class.hashCode(); }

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
