package com.nagalge.domain.handover.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.*;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.form.entity.FormVersion;
import com.nagalge.domain.form.service.FormService;
import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.entity.*;
import com.nagalge.domain.handover.repository.*;
import com.nagalge.domain.notification.service.NotificationService;
import com.nagalge.global.exception.BusinessException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

/** 인수인계 건을 만들고, 보여 주고, 상태를 바꾼다 (API-014~019, JOB-13) */
@Service
@Transactional
public class HandoverService implements CaseAccess {
    // 역할
    private static final String COMPANY_ADMIN = "company_admin";
    private static final String SUPERVISOR = "supervisor";
    private static final String PREDECESSOR = "predecessor";
    private static final String SUCCESSOR = "successor";
    // 건의 상태
    private static final String DRAFTING = "drafting";
    private static final String PENDING = "approval_pending";
    private static final String APPROVED = "approved";
    // 자료의 상태
    private static final String PROCESSING = "processing";

    private static final String DIRECT_WRITE = "direct_write";    // 감사 기록의 행동과 접근이 끝난 이유에 같이 쓴다
    private static final String ALREADY_DONE = "already_done";
    private static final int CLOSE_AFTER_DECLARATION_DAYS = 7;
    private static final int CLOSE_AFTER_APPROVAL_MONTHS = 1;
    private static final List<Integer> REMIND_BEFORE_DAYS = List.of(7, 1);
    // 종료를 선언하면 7일 전 알림의 시각이 바로 지금이라, 조금 지났어도 보낸다
    private static final int REMIND_GRACE_SECONDS = 1;

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final InvitationService invitationService;
    private final NotificationService notificationService;
    private final AuditService auditService;
    private final FormService formService;
    private final CloseJobRepository closeJobRepository;
    private final HandoverMetricRepository handoverMetricRepository;

    public HandoverService(
            Sessions sessions,
            HandoverRepository handoverRepository,
            InvitationService invitationService,
            NotificationService notificationService,
            AuditService auditService,
            FormService formService,
            HandoverMetricRepository handoverMetricRepository,
            CloseJobRepository closeJobRepository) {
        this.handoverMetricRepository = handoverMetricRepository;
        this.sessions = sessions;
        this.handoverRepository = handoverRepository;
        this.invitationService = invitationService;
        this.notificationService = notificationService;
        this.auditService = auditService;
        this.formService = formService;
        this.closeJobRepository = closeJobRepository;
    }

    private FormVersion checkCreate(Member owner, Create body) {
        String writer = body.writer().email();
        String successor = body.successor().email();
        if (writer.equalsIgnoreCase(successor)) throw new BusinessException(SAME_PERSON);
        if (owner.email.equalsIgnoreCase(writer) || owner.email.equalsIgnoreCase(successor)) {
            throw new BusinessException(SELF_ASSIGNED);
        }
        invitationService.checkEmail(writer, owner.company);
        invitationService.checkEmail(successor, owner.company);
        if (body.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
        FormVersion version = formService.source(owner, body.standardFormVersionNo());
        Map<String, Boolean> required = new HashMap<>();
        if (version != null) {
            for (var section : version.view().sections()) {
                for (var question : section.questions()) required.put(question.id(), question.required());
            }
        }
        for (var question : body.questions()) {
            if (question.sourceQuestionId() != null) {
                Boolean locked = required.remove(question.sourceQuestionId());
                if (locked == null || locked && !question.required()) {
                    throw new BusinessException(STANDARD_QUESTION_LOCKED);
                }
            }
        }
        if (!required.isEmpty()) throw new BusinessException(STANDARD_QUESTION_LOCKED);
        return version;
    }

    /** API-014 인수인계 건 생성 */
    public Created create(String memberId, UUID key, Create body) {
        Member owner = sessions.current(memberId);
        owner.require(SUPERVISOR);
        return sessions.once(
                owner,
                "createCase",
                key,
                body,
                Created.class, () -> {
                    FormVersion version = checkCreate(owner, body);
                    Handover handover =
                            handoverRepository.save(new Handover(owner, version, key, body, sessions.now()));
                    auditService.record(
                            owner,
                            owner.company.id(),
                            "access_granted",
                            handover.id(),
                            "handover_access",
                            owner.id());
                    var writer =
                            invitationService.invite(
                                    owner,
                                    owner.company,
                                    body.writer().email(),
                                    body.writer().role(),
                                    handover.id());
                    var successor =
                            invitationService.invite(
                                    owner,
                                    owner.company,
                                    body.successor().email(),
                                    SUCCESSOR,
                                    handover.id());
                    return new Created(handover.summary(SUPERVISOR), List.of(writer, successor));
                });
    }

    public boolean canJoin(String id, String role, Member.Company company) {
        var handover = handoverRepository.find(id);
        return handover != null
                && handover.active(sessions.now())
                && handover.company.id().equals(company.id())
                && (role.equals(SUCCESSOR)
                        || !handover.direct() && role.equals(handover.snapshot().writer().role()));
    }

    public void join(String id, String role, Member member, String invitationId) {
        if (!canJoin(id, role, member.company)) throw new BusinessException(INVITATION_UNUSABLE);
        Handover handover = handoverRepository.find(id);
        // 끝난 권한도 같은 계정·같은 자리를 다시 쓸 수 없다 (handover_access_one_member, one_role)
        if (handover.access.stream().anyMatch(access -> access.member.equals(member)
                || HandoverAccess.seat(access.role).equals(HandoverAccess.seat(role)))) {
            throw new BusinessException(INVITATION_USED);
        }
        String email =
                role.equals(SUCCESSOR)
                        ? handover.snapshot().successor().email()
                        : handover.snapshot().writer().email();
        if (!member.email.equalsIgnoreCase(email)) {
            throw new BusinessException(INVITATION_EMAIL_MISMATCH);
        }
        auditService.record(member, member.company.id(), "access_granted", id, "handover_access", member.id());
        handover.access.add(new HandoverAccess(handover, member, role, invitationId));
        if (handover.due != null && role.equals(SUCCESSOR)) remind(handover, member);
    }

    private List<Handover> findCompanyHandovers(Member member) {
        return member.company == null || member.ended() ? List.of()
                : handoverRepository.findByCompanyIdOrderById(Long.valueOf(member.company.id()));
    }

    public List<CaseRole> roles(Member member) {
        return findCompanyHandovers(member).stream()
                .filter(handover -> handover.active(sessions.now()) && handover.role(member) != null)
                .map(handover -> new CaseRole(handover.id(), handover.role(member), handover.status))
                .toList();
    }

    /** API-015 인수인계 건 목록 */
    public List<Summary> list(String memberId) {
        Member member = sessions.current(memberId);
        var result = new ArrayList<Summary>();
        for (Handover handover : findCompanyHandovers(member)) {
            if (!handover.active(sessions.now())) continue;
            String role = handover.role(member);
            if (role == null && member.has(COMPANY_ADMIN) && member.company.id().equals(handover.company.id())) {
                role = COMPANY_ADMIN;
            }
            if (role != null) result.add(handover.summary(role));
        }
        return result;
    }

    private Handover findVisible(String id, Member member) {
        Handover handover = handoverRepository.find(id);
        if (handover == null || !handover.active(sessions.now()) || handover.role(member) == null) {
            throw new BusinessException(NOT_FOUND);
        }
        return handover;
    }

    private Handover findOwned(String id, Member member) {
        var handover = findVisible(id, member);
        if (!handover.owner().equals(member)) throw new BusinessException(FORBIDDEN);
        return handover;
    }

    /** API-016 건 화면 */
    public Detail get(String memberId, String id) {
        Member member = sessions.current(memberId);
        Handover handover = findVisible(id, member);
        boolean owner = member.equals(handover.owner());
        boolean successor = handover.role(member).equals(SUCCESSOR);
        List<Participant> participants =
                owner
                        ? invitationService.list(member, id).stream()
                                .map(
                                        invitation ->
                                                new Participant(
                                                        invitation.role(),
                                                        invitation.email(),
                                                        invitation.id(),
                                                        invitation.status(),
                                                        handover.direct()
                                                                && !invitation.role()
                                                                        .equals(SUCCESSOR)))
                                .toList()
                        : List.of();
        return new Detail(
                handover.summary(handover.role(member)),
                successor ? null : handover.direct(),
                successor ? null : handover.materialStatus,
                participants,
                successor
                        ? List.of()
                        : handoverRepository.failures(Sessions.parseId(id)).stream()
                                .map(failedJob -> new Failure(failedJob.getJobId(), failedJob.getCode()))
                                .toList(),
                owner ? handover.declaration(sessions.now()) : null);
    }

    private void end(Handover handover, Member actor, HandoverAccess target, String reason) {
        auditService.record(
                actor, handover.company.id(), "access_ended", handover.id(), "handover_access", target.member.id());
        target.end(sessions.now(), reason);
        if (target.role.equals(PREDECESSOR)) target.member.endAccess(sessions.now());
    }

    /** API-017 직접 작성 전환 */
    public ChangedHandover switchToDirectWrite(String memberId, String id, UUID key) {
        lockForChange(memberId, id);
        Member member = sessions.current(memberId);
        var handover = findOwned(id, member);
        return sessions.once(
                member,
                "direct/" + id,
                key,
                null,
                ChangedHandover.class,
                () -> {
                    if (handover.direct()) return toAlreadyDone(handover);
                    if (handover.status.equals(PENDING)) throw new BusinessException(APPROVAL_PENDING);
                    if (!handover.status.equals(DRAFTING)) throw new BusinessException(HANDOVER_NOT_DRAFTING);
                    auditService.record(member, member.company.id(), DIRECT_WRITE, id, "handover", id);
                    for (HandoverAccess target : handover.current()) {
                        if (target.role.equals(handover.snapshot().writer().role())) {
                            end(handover, member, target, DIRECT_WRITE);
                        }
                    }
                    handover.writeDirectly(sessions.now());
                    invitationService.revokeWriter(id);
                    return new ChangedHandover(handover.summary(SUPERVISOR), null);
                });
    }

    /** API-018 종료 선언 */
    public ChangedHandover declareClose(String memberId, String id, UUID key) {
        lockForChange(memberId, id);
        Member member = sessions.current(memberId);
        var handover = findOwned(id, member);
        return sessions.once(
                member,
                "declare/" + id,
                key,
                null,
                ChangedHandover.class,
                () -> {
                    if (handover.declared != null) return toAlreadyDone(handover);
                    var now = sessions.now();
                    if (handover.approved == null) throw new BusinessException(NOT_APPROVED);
                    // 평가 전용 건은 종료할 수 없다
                    if (handover.evaluation()) throw new BusinessException(FORBIDDEN);
                    if (!handover.declaration(now).canDeclare()) throw new BusinessException(CLOSE_WINDOW_PASSED);
                    handover.declared = now;
                    handover.due = now.plusDays(CLOSE_AFTER_DECLARATION_DAYS);
                    schedule(handover);
                    return new ChangedHandover(handover.summary(SUPERVISOR), null);
                });
    }

    private ChangedHandover toAlreadyDone(Handover handover) {
        return new ChangedHandover(handover.summary(SUPERVISOR), ALREADY_DONE);
    }

    // 승인 서비스에서 같은 건의 상태 변경과 함께 호출한다.
    public void review(Member owner, String id, String status) {
        handoverRepository.lockHandover(Sessions.parseId(id));
        Handover handover = findOwned(id, owner);
        if (handover.status.equals(DRAFTING) && status.equals(PENDING)) {
            if (handover.materialStatus.equals(PROCESSING)) throw new BusinessException(MATERIAL_PROCESSING);
            handover.status = status;
            if (!handover.direct()) {
                notifyCase(handover, "approval_request", UUID.randomUUID().toString());
            }
        } else if (handover.status.equals(PENDING) && status.equals(DRAFTING)) {
            handover.status = status;
        } else if (handover.status.equals(PENDING) && status.equals(APPROVED)) {
            auditService.record(owner, owner.company.id(), "approved", id, "handover", id);
            if (handover.direct()) {
                auditService.record(owner, owner.company.id(), "self_approved", id, "handover", id);
            }
            handover.status = status;
            handover.approved = sessions.now();
            // 평가 전용 건은 계속 쓰므로 종료일과 삭제 예고가 없다 (handovers_evaluation_no_close)
            if (!handover.evaluation()) {
                handover.due = handover.approved.plusMonths(CLOSE_AFTER_APPROVAL_MONTHS);
                schedule(handover);
            }
            notifyCase(handover, "published", id);
        } else {
            throw new BusinessException(ALREADY_CHANGED);
        }
    }

    // 문서·문의·패키지 서비스는 수신자 대신 사건 번호와 종류를 넘긴다.
    // 알림 표에 본문 칸이 없어 메일 문구는 알림 종류로 정한다.
    public void notifyCase(String company, String id, String kind, String event) {
        Handover handover = handoverRepository.find(id);
        if (handover == null || !handover.active(sessions.now()) || !handover.company.id().equals(company)) {
            throw new BusinessException(NOT_FOUND);
        }
        notifyCase(handover, kind, event);
    }

    private void notifyCase(Handover handover, String kind, String event) {
        String role =
                switch (kind) {
                    case "approval_request", "inquiry", "package_failed" -> SUPERVISOR;
                    case "rejection" -> handover.snapshot().writer().role();
                    case "published", "package_ready", "knowledge_updated" -> SUCCESSOR;
                    default -> throw new BusinessException(VALIDATION_FAILED);
                };
        if (role.equals(SUCCESSOR) && handover.approved == null) {
            throw new BusinessException(NOT_APPROVED);
        }
        for (HandoverAccess access : handover.current()) {
            if (access.role.equals(role) && !access.member.ended()) {
                notificationService.enqueue(
                        handover.company.id(),
                        handover.id() + "/" + event,
                        kind,
                        handover.id(),
                        null,
                        access.member,
                        access.member.email,
                        sessions.now(),
                        null);
            }
        }
    }

    private void schedule(Handover handover) {
        notificationService.cancel(handover.id(), true);
        Member owner = handover.owner();
        for (HandoverAccess access : handover.current()) {
            if (access.member.equals(owner) || access.role.equals(SUCCESSOR)) remind(handover, access.member);
        }
    }

    private void remind(Handover handover, Member member) {
        for (int days : REMIND_BEFORE_DAYS) {
            var at = handover.due.minusDays(days);
            if (at.isBefore(sessions.now().minusSeconds(REMIND_GRACE_SECONDS))) continue;
            notificationService.enqueue(
                    handover.company.id(),
                    handover.id() + "/" + at.toLocalDate(),
                    "deletion_notice",
                    handover.id(),
                    null,
                    member,
                    member.email,
                    at,
                    handover.due);
        }
    }

    public void delete(String token, String id, UUID key) {
        lockForChange(token, id);
        Member m = sessions.current(token);
        if (m.ended()) throw new BusinessException(FORBIDDEN);
        if (auditService.wasDeleted(m, id, key)) return;
        Handover h = findOwned(id, m);
        if (h.approved != null) throw new BusinessException(ALREADY_APPROVED);
        close(h, m, CloseJobRepository.BEFORE_APPROVAL, key);
    }

    // 직접 작성에서 기존 작성자의 회원 행을 수정하므로 건을 회원 행보다 먼저 잠근다.
    private void lockForChange(String memberId, String id) {
        if (memberId == null) throw new BusinessException(UNAUTHENTICATED);
        handoverRepository.lockHandover(Sessions.parseId(id));
    }

    // '건 종료' 커맨드 (API-019·JOB-13). 접근을 끝내고 남길 기록을 저장한 뒤 삭제 작업(JOB-09)을 접수한다.
    // 하나라도 실패하면 모두 되돌려 건이 그대로 남는다. 데이터는 CasePurge가 지운다
    private void close(Handover h, Member actor, String reason, UUID requestKey) {
        var now = sessions.now();
        String company = h.company.id(), id = h.id();
        long companyId = Long.parseLong(company);
        long handoverId = Long.parseLong(id);
        auditService.record(actor, company, "deleted", id, "handover", id, requestKey);
        for (HandoverAccess target : h.current()) end(h, actor, target, reason);
        notificationService.cancel(id, false);
        if (h.approved == null)
            for (String email :
                    List.of(h.snapshot().writer().email(), h.snapshot().successor().email()))
                notificationService.enqueue(
                        company, id, "closed", null, null, null, email, now, now);
        handoverMetricRepository.capture(companyId, handoverId, now);
        sessions.forgetCase(id);
        h.close();
        handoverRepository.flush();
        closeJobRepository.stopOthers(companyId, handoverId);
        closeJobRepository.enqueue(companyId, handoverId, reason);
    }

    // 종료일이 된 건 하나를 종료한다 (JOB-13). 목록을 읽은 뒤 바뀌었을 수 있어 잠그고 다시 확인한다.
    // 이미 종료했거나 아직 기한이 아니면 false
    public boolean closeDue(long id) {
        handoverRepository.lockHandover(id);
        Handover h = handoverRepository.findById(id).orElse(null);
        if (h == null || h.closed() || h.due == null || h.due.isAfter(sessions.now())) return false;
        String reason = h.declared == null ? CloseJobRepository.DEADLINE : CloseJobRepository.DECLARED;
        close(h, null, reason, null);
        return true;
    }
}
