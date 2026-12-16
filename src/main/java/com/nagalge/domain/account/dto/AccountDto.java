package com.nagalge.domain.account.dto;

import com.nagalge.domain.account.entity.Member;

import jakarta.validation.constraints.*;

import java.time.OffsetDateTime;
import java.util.List;

public class AccountDto {
    public record Company(String id, String name) {
        public static Company from(Member.Company company) {
            return company == null ? null : new Company(company.id(), company.name());
        }
    }

    public record Login(@Email @NotBlank @Size(max = 254) String email, @NotBlank String password) {
        @Override
        public String toString() {
            return "Login";
        }
    }

    public record Signup(@NotBlank String password, @NotBlank String passwordConfirm) {
        @Override
        public String toString() {
            return "Signup";
        }
    }

    public record Register(
            @NotBlank String name, @Email @NotBlank @Size(max = 254) String adminEmail) {}

    public record Supervisor(
            @Email @Size(max = 254) String supervisorEmail, Boolean selfAsSupervisor) {}

    public record CaseRole(String handoverId, String role, String status) {}

    public record Landing(String type, String handoverId) {}

    public record Me(
            String memberId,
            String email,
            boolean isSuperAdmin,
            Company company,
            List<String> menus,
            List<CaseRole> handovers,
            Landing landing) {}

    public record Invite(
            String id,
            String email,
            String role,
            String status,
            String handoverId,
            OffsetDateTime sentAt,
            OffsetDateTime expiresAt,
            OffsetDateTime resendableAt) {}

    public record Preview(
            String email,
            String role,
            String companyName,
            boolean accountExists,
            OffsetDateTime expiresAt) {}

    public record Registration(Company company, Invite invitation) {}
}
