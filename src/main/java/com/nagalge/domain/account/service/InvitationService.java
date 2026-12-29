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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

/** 초대를 보내고 받는다. 회사 등록과 상급자 지정도 초대로 시작한다 (API-002~010) */
@Service
@Transactional
public class InvitationService {
    // 역할
    private static final String SUPER_ADMIN = "super_admin";
    private static final String COMPANY_ADMIN = "company_admin";
    private static final String SUPERVISOR = "supervisor";
    private static final String SUCCESSOR = "successor";

    private static final String HANDOVER_APPROVED = "approved";    // 건의 상태
    private static final String ALREADY_DONE = "already_done";
    private static final int EXPIRE_DAYS = 1;    // 초대가 만료되는 날. 이때부터 다시 보낼 수 있다

    private final Sessions sessions;
    private final AccountService accountService;
    private final CompanyRepository companyRepository;
    private final InvitationRepository invitationRepository;
    private final NotificationService notificationService;
    private final AuditService auditService;
    private final ObjectProvider<CaseAccess> caseAccessProvider;
    private final InviteTokens inviteTokens;

    public InvitationService(
            Sessions sessions,
            AccountService accountService,
            CompanyRepository companyRepository,
            InvitationRepository invitationRepository,
            NotificationService notificationService,
            AuditService auditService,
            ObjectProvider<CaseAccess> caseAccessProvider,
            InviteTokens inviteTokens) {
        this.inviteTokens = inviteTokens;
        this.sessions = sessions;
        this.accountService = accountService;
        this.companyRepository = companyRepository;
        this.invitationRepository = invitationRepository;
        this.notificationService = notificationService;
        this.auditService = auditService;
        this.caseAccessProvider = caseAccessProvider;
    }

    /** API-002 내 계정과 첫 화면 */
    public Me getMe(Member member) {
        var roles = caseAccessProvider.getObject().roles(member);
        return new Me(
                member.id(),
                member.email,
                member.has(SUPER_ADMIN),
                member.ended() ? null : Company.from(member.company),
                member.menus(),
                roles,
                toLanding(member, roles));
    }

    // 맡은 건이 하나뿐이면 목록을 거치지 않고 그 건으로 보낸다
    private Landing toLanding(Member member, List<CaseRole> roles) {
        if (roles.size() == 1 && !member.has(COMPANY_ADMIN) && !member.has(SUPERVISOR)) {
            CaseRole caseRole = roles.getFirst();
            return new Landing(toCaseScreen(caseRole), caseRole.handoverId());
        }
        if (member.has(SUPER_ADMIN)) return new Landing("admin_home", null);
        if (member.has(COMPANY_ADMIN)) return new Landing("company_home", null);
        if (member.has(SUPERVISOR) || roles.size() > 1) return new Landing("handover_list", null);
        return new Landing("no_access", null);
    }

    private String toCaseScreen(CaseRole caseRole) {
        if (!caseRole.role().equals(SUCCESSOR)) return "writing";
        return caseRole.status().equals(HANDOVER_APPROVED) ? "document" : "waiting";
    }

    public void checkEmail(String email, Member.Company company) {
        Member found = accountService.find(email);
        if (found != null && (found.company == null || !company.id().equals(found.company.id()))) {
            throw new BusinessException(MEMBER_OF_OTHER_COMPANY);
        }
        if (found != null && found.ended()) throw new BusinessException(FORBIDDEN);
    }

    private Invite send(Invitation invitation) {
        invitation.renew(sessions.now());
        invitation.seal(inviteTokens.token(invitation));
        notificationService.enqueue(
                invitation.company.id(),
                "invite/" + invitation.id() + "/" + invitation.sent,
                "invitation",
                invitation.caseId,
                invitation.id(),
                accountService.find(invitation.email),
                invitation.email,
                invitation.sent,
                null);
        return invitation.view(sessions.now());
    }

    public Invite invite(
            Member sender, Member.Company company, String email, String role, String caseId) {
        checkEmail(email, company);
        var invitation =
                new Invitation(
                        email.toLowerCase(Locale.ROOT),
                        role,
                        caseId,
                        company,
                        sender,
                        sessions.now());
        invitationRepository.save(invitation);
        return send(invitation);
    }

    /** API-009 회사 등록과 관리자 초대 */
    public Registration register(String memberId, UUID key, Register request) {
        Member admin = sessions.current(memberId);
        admin.require(SUPER_ADMIN);
        return sessions.once(
                admin,
                "company",
                key,
                request, Registration.class,
                () -> {
                    var company = companyRepository.save(new Member.Company(request.name(), key));
                    return new Registration(
                            Company.from(company),
                            invite(admin, company, request.adminEmail(), COMPANY_ADMIN, null));
                });
    }

    private void grant(Member member) {
        if (!member.has(SUPERVISOR)) {
            auditService.record(member, member.company.id(), "access_granted", null, "member", member.id());
            member.grant(SUPERVISOR);
        }
    }

    /** API-010 상급자 초대·지정 */
    public AssignedSupervisor assignSupervisor(String memberId, UUID key, Supervisor request) {
        Member admin = sessions.current(memberId);
        admin.require(COMPANY_ADMIN);
        return sessions.once(
                admin,
                "supervisor",
                key,
                request,
                AssignedSupervisor.class,
                () -> {
                    if (request.supervisorEmail() != null
                            && request.selfAsSupervisor() == null
                            && !request.supervisorEmail().isBlank()) {
                        if (admin.email.equalsIgnoreCase(request.supervisorEmail())) {
                            throw new BusinessException(VALIDATION_FAILED);
                        }
                        return AssignedSupervisor.invited(invite(admin, admin.company,
                                request.supervisorEmail(), SUPERVISOR, null));
                    }
                    if (request.supervisorEmail() != null
                            || !Boolean.TRUE.equals(request.selfAsSupervisor())) {
                        throw new BusinessException(VALIDATION_FAILED);
                    }
                    boolean done = admin.has(SUPERVISOR);
                    grant(admin);
                    return new AssignedSupervisor(null, admin.id(), SUPERVISOR, done ? ALREADY_DONE : null);
                });
    }

    private boolean isAllowed(Invitation invitation) {
        Member existing = accountService.find(invitation.email);
        return !invitation.sender.ended()
                && (existing == null || !existing.ended())
                && (invitation.caseId == null || caseAccessProvider.getObject()
                        .canJoin(invitation.caseId, invitation.role, invitation.company));
    }

    private Invitation findUsable(String link, boolean preview) {
        Invitation invitation = invitationRepository.findByDigest(Invitation.digest(link));
        if (invitation != null && !preview && invitation.state.equals(Invitation.ACCEPTED) && isAllowed(invitation)) {
            throw new BusinessException(INVITATION_USED);
        }
        if (invitation == null
                || !invitation.view(sessions.now()).status().equals(Invitation.PENDING)
                || !isAllowed(invitation)) {
            throw new BusinessException(INVITATION_UNUSABLE);
        }
        return invitation;
    }

    /** API-003 초대 링크 열기 */
    public Preview getInvitation(String link) {
        var invitation = findUsable(link, true);
        return new Preview(
                invitation.email,
                invitation.role,
                invitation.company.name(),
                accountService.find(invitation.email) != null,
                invitation.sent.plusDays(EXPIRE_DAYS));
    }

    /** API-004 초대로 가입, API-005 회원이 초대 수락. 가입이면 memberId가, 수락이면 signup이 null이다 */
    public Member accept(String link, Signup signup, String memberId) {
        Member member = signup == null ? sessions.current(memberId) : null;
        var invitation = findUsable(link, false);
        if (signup != null) {
            if (!signup.password().equals(signup.passwordConfirm())) {
                throw new BusinessException(PASSWORD_MISMATCH);
            }
            if (accountService.find(invitation.email) != null) throw new BusinessException(ACCOUNT_EXISTS);
            member = accountService.create(invitation.email, invitation.company, signup.password());
        } else {
            if (!member.email.equals(invitation.email)) {
                throw new BusinessException(INVITATION_EMAIL_MISMATCH);
            }
            checkEmail(member.email, invitation.company);
        }
        // 접근 권한 행은 수락한 초대(번호·건·역할·계정)를 가리키므로 초대를 먼저 기록한다
        invitation.accept(member, sessions.now());
        invitationRepository.saveAndFlush(invitation);
        if (invitation.caseId != null) {
            caseAccessProvider.getObject().join(invitation.caseId, invitation.role, member, invitation.id());
        } else if (invitation.role.equals(SUPERVISOR)) {
            grant(member);
        } else {
            member.grant(COMPANY_ADMIN);
        }
        notificationService.revokeInvite(invitation.id());
        return member;
    }

    /** API-006 내가 보낸 초대 목록 */
    public List<Invite> list(Member member, String id) {
        return invitationRepository.findOpenBySender(Long.parseLong(member.id())).stream()
                .filter(invitation -> !member.ended() && (id == null || id.equals(invitation.caseId)))
                .map(invitation -> invitation.view(sessions.now()))
                .toList();
    }

    public void remove(String id) {
        var rows = invitationRepository.findByCaseId(id);
        rows.forEach(invitation -> sessions.forgetInvite(invitation.id()));
        invitationRepository.deleteAll(rows);
    }

    public void revokeWriter(String id) {
        for (var invitation : invitationRepository.findByCaseId(id)) {
            if (id.equals(invitation.caseId)
                    && !invitation.role.equals(SUCCESSOR)
                    && !invitation.state.equals(Invitation.ACCEPTED)) {
                invitation.state = Invitation.CANCELLED;
                notificationService.revokeInvite(invitation.id());
            }
        }
    }

    /** API-007 초대 취소 */
    public ChangedInvite cancel(String memberId, String invitationId) {
        Member member = sessions.current(memberId);
        Invitation invitation = findSent(invitationId, member);
        if (invitation.state.equals(Invitation.ACCEPTED)) throw new BusinessException(INVITATION_USED);
        if (invitation.state.equals(Invitation.CANCELLED)) {
            return new ChangedInvite(invitation.view(sessions.now()), ALREADY_DONE);
        }
        invitation.state = Invitation.CANCELLED;
        notificationService.revokeInvite(invitationId);
        return new ChangedInvite(invitation.view(sessions.now()), null);
    }

    /** API-008 같은 사람에게 다시 보내기 */
    public ChangedInvite resend(String memberId, String invitationId, UUID key) {
        Member member = sessions.current(memberId);
        Invitation invitation = findSent(invitationId, member);
        return sessions.once(
                member,
                "resend/" + invitationId,
                key,
                null,
                ChangedInvite.class,
                () -> {
                    if (invitation.state.equals(Invitation.ACCEPTED)) {
                        throw new BusinessException(INVITATION_USED);
                    }
                    if (sessions.now().isBefore(invitation.sent.plusDays(EXPIRE_DAYS))) {
                        throw new BusinessException(RESEND_TOO_SOON);
                    }
                    notificationService.revokeInvite(invitationId);
                    return new ChangedInvite(send(invitation), null);
                });
    }

    // 자기가 보낸 초대만 찾는다. 남의 초대이거나 더는 쓸 수 없는 초대면 404로 숨긴다
    private Invitation findSent(String invitationId, Member member) {
        var invitation = invitationRepository.findById(Sessions.parseId(invitationId)).orElse(null);
        if (invitation == null || !invitation.sender.equals(member) || !isAllowed(invitation)) {
            throw new BusinessException(NOT_FOUND);
        }
        return invitation;
    }
}
