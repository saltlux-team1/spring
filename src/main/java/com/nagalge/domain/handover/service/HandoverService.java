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

@Service
@Transactional
public class HandoverService implements CaseAccess {
    private final Sessions sessions;
    private final HandoverRepository cases;
    private final InvitationService invitations;
    private final NotificationService notifications;
    private final AuditService audit;
    private final FormService forms;
    private final CloseJobRepository closeJobRepository;
    private final HandoverMetricRepository metrics;

    public HandoverService(
            Sessions sessions,
            HandoverRepository cases,
            InvitationService invitations,
            NotificationService notifications,
            AuditService audit,
            FormService forms,
            HandoverMetricRepository metrics,
            CloseJobRepository closeJobRepository) {
        this.metrics = metrics;
        this.sessions = sessions;
        this.cases = cases;
        this.invitations = invitations;
        this.notifications = notifications;
        this.audit = audit;
        this.forms = forms;
        this.closeJobRepository = closeJobRepository;
    }

    private FormVersion validate(Member owner, Create body) {
        String writer = body.writer().email(), successor = body.successor().email();
        if (writer.equalsIgnoreCase(successor)) throw new BusinessException(SAME_PERSON);
        if (owner.email.equalsIgnoreCase(writer) || owner.email.equalsIgnoreCase(successor))
            throw new BusinessException(SELF_ASSIGNED);
        invitations.checkEmail(writer, owner.company);
        invitations.checkEmail(successor, owner.company);
        if (body.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
        FormVersion version = forms.source(owner, body.standardFormVersionNo());
        Map<String, Boolean> required = new HashMap<>();
        if (version != null)
            for (var s : version.view().sections())
                for (var q : s.questions()) required.put(q.id(), q.required());
        for (var q : body.questions())
            if (q.sourceQuestionId() != null) {
                Boolean locked = required.remove(q.sourceQuestionId());
                if (locked == null || locked && !q.required())
                    throw new BusinessException(STANDARD_QUESTION_LOCKED);
            }
        if (!required.isEmpty()) throw new BusinessException(STANDARD_QUESTION_LOCKED);
        return version;
    }

    public Created create(String token, UUID key, Create body) {
        Member owner = sessions.current(token);
        owner.require("supervisor");
        return sessions.once(
                owner,
                "createCase",
                key,
                body,
                Created.class, () -> {
                    FormVersion version = validate(owner, body);
                    Handover h = cases.save(new Handover(owner, version, key, body, sessions.now()));
                    audit.record(
                            owner,
                            owner.company.id(),
                            "access_granted",
                            h.id(),
                            "handover_access",
                            owner.id());
                    var writer =
                            invitations.invite(
                                    owner,
                                    owner.company,
                                    body.writer().email(),
                                    body.writer().role(),
                                    h.id());
                    var successor =
                            invitations.invite(
                                    owner,
                                    owner.company,
                                    body.successor().email(),
                                    "successor",
                                    h.id());
                    return new Created(h.summary("supervisor"), List.of(writer, successor));
                });
    }

    public boolean canJoin(String id, String role, Member.Company company) {
        var h = cases.find(id);
        return h != null
                && h.active(sessions.now())
                && h.company.id().equals(company.id())
                && (role.equals("successor")
                        || !h.direct() && role.equals(h.snapshot().writer().role()));
    }

    public void join(String id, String role, Member m, String invitationId) {
        if (!canJoin(id, role, m.company)) throw new BusinessException(INVITATION_UNUSABLE);
        Handover h = cases.find(id);
        // 끝난 권한도 같은 계정·같은 자리를 다시 쓸 수 없다 (handover_access_one_member, one_role)
        if (h.access.stream().anyMatch(a -> a.member.equals(m)
                || HandoverAccess.seat(a.role).equals(HandoverAccess.seat(role))))
            throw new BusinessException(INVITATION_USED);
        String email =
                role.equals("successor")
                        ? h.snapshot().successor().email()
                        : h.snapshot().writer().email();
        if (!m.email.equalsIgnoreCase(email))
            throw new BusinessException(INVITATION_EMAIL_MISMATCH);
        audit.record(m, m.company.id(), "access_granted", id, "handover_access", m.id());
        h.access.add(new HandoverAccess(h, m, role, invitationId));
        if (h.due != null && role.equals("successor")) remind(h, m);
    }

    private List<Handover> companyCases(Member member) {
        return member.company == null || member.ended() ? List.of()
                : cases.findByCompanyIdOrderById(Long.valueOf(member.company.id()));
    }

    public List<CaseRole> roles(Member m) {
        return companyCases(m).stream()
                .filter(h -> h.active(sessions.now()) && h.role(m) != null)
                .map(h -> new CaseRole(h.id(), h.role(m), h.status))
                .toList();
    }

    public List<Summary> list(String token) {
        Member m = sessions.current(token);
        var result = new ArrayList<Summary>();
        for (Handover h : companyCases(m)) {
            if (!h.active(sessions.now())) continue;
            String role = h.role(m);
            if (role == null && m.has("company_admin") && m.company.id().equals(h.company.id()))
                role = "company_admin";
            if (role != null) result.add(h.summary(role));
        }
        return result;
    }

    private Handover visible(String id, Member m) {
        Handover h = cases.find(id);
        if (h == null || !h.active(sessions.now()) || h.role(m) == null)
            throw new BusinessException(NOT_FOUND);
        return h;
    }

    private Handover owned(String id, Member m) {
        var h = visible(id, m);
        if (!h.owner().equals(m)) throw new BusinessException(FORBIDDEN);
        return h;
    }

    public Detail detail(String token, String id) {
        Member m = sessions.current(token);
        Handover h = visible(id, m);
        boolean owner = m.equals(h.owner()), successor = h.role(m).equals("successor");
        List<Participant> participants =
                owner
                        ? invitations.list(m, id).stream()
                                .map(
                                        i ->
                                                new Participant(
                                                        i.role(),
                                                        i.email(),
                                                        i.id(),
                                                        i.status(),
                                                        h.direct()
                                                                && !i.role()
                                                                        .equals("successor")))
                                .toList()
                        : List.of();
        return new Detail(
                h.summary(h.role(m)),
                successor ? null : h.direct(),
                successor ? null : h.materialStatus,
                participants,
                successor
                        ? List.of()
                        : cases.failures(Sessions.parseId(id)).stream()
                                .map(f -> new Failure(f.getJobId(), f.getCode()))
                                .toList(),
                owner ? h.declaration(sessions.now()) : null);
    }

    private void end(Handover h, Member actor, HandoverAccess target, String reason) {
        audit.record(
                actor, h.company.id(), "access_ended", h.id(), "handover_access", target.member.id());
        target.end(sessions.now(), reason);
        if (target.role.equals("predecessor")) target.member.endAccess(sessions.now());
    }

    public Map<String, Object> change(String token, String id, UUID key, boolean direct) {
        lockForChange(token, id);
        Member m = sessions.current(token);
        var h = owned(id, m);
        return sessions.onceMap(
                m,
                (direct ? "direct/" : "declare/") + id,
                key,
                null,
                () -> {
                    if (direct ? h.direct() : h.declared != null)
                        return Map.of(
                                "handover", h.summary("supervisor"), "notice", "already_done");
                    if (direct) {
                        if (h.status.equals("approval_pending"))
                            throw new BusinessException(APPROVAL_PENDING);
                        if (!h.status.equals("drafting"))
                            throw new BusinessException(HANDOVER_NOT_DRAFTING);
                        audit.record(m, m.company.id(), "direct_write", id, "handover", id);
                        for (HandoverAccess target : h.current())
                            if (target.role.equals(h.snapshot().writer().role()))
                                end(h, m, target, "direct_write");
                        h.writeDirectly(sessions.now());
                        invitations.revokeWriter(id);
                    } else {
                        var now = sessions.now();
                        if (h.approved == null) throw new BusinessException(NOT_APPROVED);
                        // 평가 전용 건은 종료할 수 없다
                        if (h.evaluation()) throw new BusinessException(FORBIDDEN);
                        if (!h.declaration(now).canDeclare())
                            throw new BusinessException(CLOSE_WINDOW_PASSED);
                        h.declared = now;
                        h.due = now.plusDays(7);
                        schedule(h);
                    }
                    return Map.of("handover", h.summary("supervisor"));
                });
    }

    // 승인 서비스에서 같은 건의 상태 변경과 함께 호출한다.
    public void review(Member owner, String id, String status) {
        cases.lockHandover(Sessions.parseId(id));
        Handover h = owned(id, owner);
        if (h.status.equals("drafting") && status.equals("approval_pending")) {
            if (h.materialStatus.equals("processing")) throw new BusinessException(MATERIAL_PROCESSING);
            h.status = status;
            if (!h.direct())
                notifyCase(h, "approval_request", UUID.randomUUID().toString());
        } else if (h.status.equals("approval_pending") && status.equals("drafting"))
            h.status = status;
        else if (h.status.equals("approval_pending") && status.equals("approved")) {
            audit.record(owner, owner.company.id(), "approved", id, "handover", id);
            if (h.direct())
                audit.record(owner, owner.company.id(), "self_approved", id, "handover", id);
            h.status = status;
            h.approved = sessions.now();
            // 평가 전용 건은 계속 쓰므로 종료일과 삭제 예고가 없다 (handovers_evaluation_no_close)
            if (!h.evaluation()) {
                h.due = h.approved.plusMonths(1);
                schedule(h);
            }
            notifyCase(h, "published", id);
        } else throw new BusinessException(ALREADY_CHANGED);
    }

    // 문서·문의·패키지 서비스는 수신자 대신 사건 번호와 종류를 넘긴다.
    // 알림 표에 본문 칸이 없어 메일 문구는 알림 종류로 정한다.
    public void notifyCase(String company, String id, String kind, String event) {
        Handover h = cases.find(id);
        if (h == null || !h.active(sessions.now()) || !h.company.id().equals(company))
            throw new BusinessException(NOT_FOUND);
        notifyCase(h, kind, event);
    }

    private void notifyCase(Handover h, String kind, String event) {
        String role =
                switch (kind) {
                    case "approval_request", "inquiry", "package_failed" -> "supervisor";
                    case "rejection" -> h.snapshot().writer().role();
                    case "published", "package_ready", "knowledge_updated" -> "successor";
                    default -> throw new BusinessException(VALIDATION_FAILED);
                };
        if (role.equals("successor") && h.approved == null)
            throw new BusinessException(NOT_APPROVED);
        for (HandoverAccess a : h.current())
            if (a.role.equals(role) && !a.member.ended())
                notifications.enqueue(
                        h.company.id(),
                        h.id() + "/" + event,
                        kind,
                        h.id(),
                        null,
                        a.member,
                        a.member.email,
                        sessions.now(),
                        null);
    }

    private void schedule(Handover h) {
        notifications.cancel(h.id(), true);
        Member owner = h.owner();
        for (HandoverAccess a : h.current())
            if (a.member.equals(owner) || a.role.equals("successor")) remind(h, a.member);
    }

    private void remind(Handover h, Member m) {
        for (int days : new int[] {7, 1}) {
            var at = h.due.minusDays(days);
            if (at.isBefore(sessions.now().minusSeconds(1))) continue;
            notifications.enqueue(
                    h.company.id(),
                    h.id() + "/" + at.toLocalDate(),
                    "deletion_notice",
                    h.id(),
                    null,
                    m,
                    m.email,
                    at,
                    h.due);
        }
    }

    public void delete(String token, String id, UUID key) {
        lockForChange(token, id);
        Member m = sessions.current(token);
        if (m.ended()) throw new BusinessException(FORBIDDEN);
        if (audit.wasDeleted(m, id, key)) return;
        Handover h = owned(id, m);
        if (h.approved != null) throw new BusinessException(ALREADY_APPROVED);
        close(h, m, CloseJobRepository.BEFORE_APPROVAL, key);
    }

    // 직접 작성에서 기존 작성자의 회원 행을 수정하므로 건을 회원 행보다 먼저 잠근다.
    private void lockForChange(String token, String id) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        cases.lockHandover(Sessions.parseId(id));
    }

    // '건 종료' 커맨드 (API-019·JOB-13). 접근을 끝내고 남길 기록을 저장한 뒤 삭제 작업(JOB-09)을 접수한다.
    // 하나라도 실패하면 모두 되돌려 건이 그대로 남는다. 데이터는 CasePurge가 지운다
    private void close(Handover h, Member actor, String reason, UUID requestKey) {
        var now = sessions.now();
        String company = h.company.id(), id = h.id();
        long companyId = Long.parseLong(company);
        long handoverId = Long.parseLong(id);
        audit.record(actor, company, "deleted", id, "handover", id, requestKey);
        for (HandoverAccess target : h.current()) end(h, actor, target, reason);
        notifications.cancel(id, false);
        if (h.approved == null)
            for (String email :
                    List.of(h.snapshot().writer().email(), h.snapshot().successor().email()))
                notifications.enqueue(
                        company, id, "closed", null, null, null, email, now, now);
        metrics.capture(companyId, handoverId, now);
        sessions.forgetCase(id);
        h.close();
        cases.flush();
        closeJobRepository.stopOthers(companyId, handoverId);
        closeJobRepository.enqueue(companyId, handoverId, reason);
    }

    // 종료일이 된 건 하나를 종료한다 (JOB-13). 목록을 읽은 뒤 바뀌었을 수 있어 잠그고 다시 확인한다.
    // 이미 종료했거나 아직 기한이 아니면 false
    public boolean closeDue(long id) {
        cases.lockHandover(id);
        Handover h = cases.findById(id).orElse(null);
        if (h == null || h.closed() || h.due == null || h.due.isAfter(sessions.now())) return false;
        String reason = h.declared == null ? CloseJobRepository.DEADLINE : CloseJobRepository.DECLARED;
        close(h, null, reason, null);
        return true;
    }
}
