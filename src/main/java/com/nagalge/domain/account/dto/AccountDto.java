package com.nagalge.domain.account.dto;

import com.nagalge.domain.account.entity.Member;

import com.fasterxml.jackson.annotation.JsonInclude;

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

    /** API-006 내가 보낸 초대 목록 */
    public record Invites(List<Invite> items) {}

    /** API-007 취소하거나 API-008 다시 보낸 초대 */
    public record ChangedInvite(
            Invite invitation,
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 이미 취소한 초대면 already_done, 아니면 null
    ) {}

    /** API-010 상급자 초대·지정. 초대했으면 invitation만, 자기를 지정했으면 memberId와 role이 있다. null은 응답에서 빠진다 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AssignedSupervisor(
            Invite invitation,
            String memberId,
            String role,
            String notice                       // 이미 상급자면 already_done
    ) {
        public static AssignedSupervisor invited(Invite invitation) {
            return new AssignedSupervisor(invitation, null, null, null);
        }
    }

    public record Preview(
            String email,
            String role,
            String companyName,
            boolean accountExists,
            OffsetDateTime expiresAt) {}

    public record Registration(Company company, Invite invitation) {}
}
