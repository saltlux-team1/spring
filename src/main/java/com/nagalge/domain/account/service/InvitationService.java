package com.nagalge.domain.account.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Invitation;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.notification.service.NotificationService;
import com.nagalge.global.exception.BusinessException;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;

@Service
public class InvitationService {
    private final Sessions sessions;
    private final AccountRepository accounts;
    private final InvitationRepository invites;
    private final NotificationService notifications;
    private final AuditService audit;
    private final ObjectProvider<CaseAccess> access;

    public InvitationService(
            Sessions sessions,
            AccountRepository accounts,
            InvitationRepository invites,
            NotificationService notifications,
            AuditService audit,
            ObjectProvider<CaseAccess> access) {
        this.sessions = sessions;
        this.accounts = accounts;
        this.invites = invites;
        this.notifications = notifications;
        this.audit = audit;
        this.access = access;
    }

    public Me me(Member m) {
        synchronized (sessions) {
            var roles = access.getObject().roles(m);
            String type =
                    m.has("super_admin")
                            ? "admin_home"
                            : m.has("company_admin")
                                    ? "company_home"
                                    : m.has("supervisor") || roles.size() > 1
                                            ? "handover_list"
                                            : "no_access";
            String id = null;
            if (roles.size() == 1 && !m.has("company_admin") && !m.has("supervisor")) {
                CaseRole r = roles.getFirst();
                id = r.handoverId();
                type =
                        r.role().equals("successor")
                                ? (r.status().equals("approved") ? "document" : "waiting")
                                : "writing";
            }
            return new Me(
                    m.id,
                    m.email,
                    m.has("super_admin"),
                    m.ended() ? null : m.company,
                    m.menus(),
                    roles,
                    new Landing(type, id));
        }
    }

    public void checkEmail(String email, Member.Company company) {
        Member found = accounts.find(email);
        if (found != null && !company.equals(found.company))
            throw new BusinessException(MEMBER_OF_OTHER_COMPANY);
        if (found != null && found.ended()) throw new BusinessException(FORBIDDEN);
    }

    private Invite send(Invitation i) {
        String token = i.renew(sessions.now());
        notifications.enqueue(
                "invite/" + i.id + "/" + i.sent,
                "invitation",
                i.caseId,
                accounts.find(i.email),
                i.email,
                i.company.name() + "\n/invitations/" + token,
                i.sent,
                null);
        return i.view(sessions.now());
    }

    public Invite invite(
            Member sender, Member.Company company, String email, String role, String caseId) {
        checkEmail(email, company);
        var i =
                new Invitation(
                        accounts.next(),
                        email.toLowerCase(Locale.ROOT),
                        role,
                        caseId,
                        company,
                        sender);
        invites.save(i);
        return send(i);
    }

    public Registration register(String token, UUID key, Register req) {
        synchronized (sessions) {
            Member admin = sessions.current(token);
            admin.require("super_admin");
            return sessions.once(
                    admin,
                    "company",
                    key,
                    req,
                    () -> {
                        var company = new Member.Company(accounts.next(), req.name());
                        return new Registration(
                                company,
                                invite(admin, company, req.adminEmail(), "company_admin", null));
                    });
        }
    }

    private void grant(Member m) {
        if (!m.has("supervisor")) {
            audit.record(m, m.company.id(), "access_granted", null, "member", m.id);
            m.grant("supervisor");
        }
    }

    public ResponseEntity<?> supervisor(String token, UUID key, Supervisor req) {
        synchronized (sessions) {
            Member admin = sessions.current(token);
            admin.require("company_admin");
            return sessions.once(
                    admin,
                    "supervisor",
                    key,
                    req,
                    () -> {
                        if (req.supervisorEmail() != null
                                && req.selfAsSupervisor() == null
                                && !req.supervisorEmail().isBlank()) {
                            if (admin.email.equalsIgnoreCase(req.supervisorEmail()))
                                throw new BusinessException(VALIDATION_FAILED);
                            return ResponseEntity.status(201)
                                    .body(
                                            Map.of(
                                                    "invitation",
                                                    invite(
                                                            admin,
                                                            admin.company,
                                                            req.supervisorEmail(),
                                                            "supervisor",
                                                            null)));
                        }
                        if (req.supervisorEmail() != null
                                || !Boolean.TRUE.equals(req.selfAsSupervisor()))
                            throw new BusinessException(VALIDATION_FAILED);
                        boolean done = admin.has("supervisor");
                        grant(admin);
                        return ResponseEntity.ok(
                                done
                                        ? Map.of(
                                                "memberId",
                                                admin.id,
                                                "role",
                                                "supervisor",
                                                "notice",
                                                "already_done")
                                        : Map.of("memberId", admin.id, "role", "supervisor"));
                    });
        }
    }

    private boolean allowed(Invitation i) {
        Member existing = accounts.find(i.email);
        return !i.sender.ended()
                && (existing == null || !existing.ended())
                && (i.caseId == null || access.getObject().canJoin(i.caseId, i.role, i.company));
    }

    private Invitation pending(String link, boolean preview) {
        Invitation i = invites.byToken(link);
        if (i != null && !preview && i.state.equals("accepted") && allowed(i))
            throw new BusinessException(INVITATION_USED);
        if (i == null || !i.view(sessions.now()).status().equals("pending") || !allowed(i))
            throw new BusinessException(INVITATION_UNUSABLE);
        return i;
    }

    public Preview preview(String link) {
        synchronized (sessions) {
            var i = pending(link, true);
            return new Preview(
                    i.email,
                    i.role,
                    i.company.name(),
                    accounts.find(i.email) != null,
                    i.sent.plusDays(1));
        }
    }

    public Member accept(String link, Signup signup, String token) {
        synchronized (sessions) {
            Member m = signup == null ? sessions.current(token) : null;
            var i = pending(link, false);
            if (signup != null) {
                if (!signup.password().equals(signup.passwordConfirm()))
                    throw new BusinessException(PASSWORD_MISMATCH);
                if (accounts.find(i.email) != null) throw new BusinessException(ACCOUNT_EXISTS);
                m = accounts.prepare(i.email, i.company, signup.password());
            } else {
                if (!m.email.equals(i.email))
                    throw new BusinessException(INVITATION_EMAIL_MISMATCH);
                checkEmail(m.email, i.company);
            }
            if (i.caseId != null) access.getObject().join(i.caseId, i.role, m);
            else if (i.role.equals("supervisor")) grant(m);
            else m.grant("company_admin");
            if (signup != null) accounts.save(m);
            i.state = "accepted";
            notifications.revokeInvite(i.id);
            return m;
        }
    }

    public List<Invite> list(Member m, String id) {
        synchronized (sessions) {
            return invites.all().stream()
                    .filter(i -> i.sender == m && !m.ended() && (id == null || id.equals(i.caseId)))
                    .map(i -> i.view(sessions.now()))
                    .toList();
        }
    }

    public void remove(String id) {
        invites.all()
                .removeIf(
                        i -> {
                            if (!id.equals(i.caseId)) return false;
                            sessions.forgetInvite(i.id);
                            return true;
                        });
    }

    public void revokeWriter(String id) {
        for (var i : invites.all())
            if (id.equals(i.caseId) && !i.role.equals("successor") && !i.state.equals("accepted")) {
                i.state = "cancelled";
                notifications.revokeInvite(i.id);
            }
    }

    public Map<String, Object> change(String token, String id, UUID key) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            var i = invites.find(id);
            if (i == null || i.sender != m || !allowed(i)) throw new BusinessException(NOT_FOUND);
            if (key != null)
                return sessions.once(
                        m,
                        "resend/" + id,
                        key,
                        null,
                        () -> {
                            if (i.state.equals("accepted"))
                                throw new BusinessException(INVITATION_USED);
                            if (sessions.now().isBefore(i.sent.plusDays(1)))
                                throw new BusinessException(RESEND_TOO_SOON);
                            notifications.revokeInvite(id);
                            return Map.of("invitation", send(i));
                        });
            if (i.state.equals("accepted")) throw new BusinessException(INVITATION_USED);
            if (i.state.equals("cancelled"))
                return Map.of("invitation", i.view(sessions.now()), "notice", "already_done");
            i.state = "cancelled";
            notifications.revokeInvite(id);
            return Map.of("invitation", i.view(sessions.now()));
        }
    }
}
