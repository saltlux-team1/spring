package com.nagalge.domain.handover.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.*;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.form.entity.Form;
import com.nagalge.domain.form.service.FormService;
import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.notification.service.NotificationService;
import com.nagalge.global.exception.BusinessException;

import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;

@Service
public class HandoverService implements CaseAccess {
    private final Sessions sessions;
    private final HandoverRepository cases;
    private final InvitationService invitations;
    private final NotificationService notifications;
    private final AuditService audit;
    private final FormService forms;
    private final List<CaseCleanup> cleaners;
    private final Queue<CaseCleanup.Closed> pending =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    public HandoverService(
            Sessions sessions,
            HandoverRepository cases,
            InvitationService invitations,
            NotificationService notifications,
            AuditService audit,
            FormService forms,
            List<CaseCleanup> cleaners) {
        this.sessions = sessions;
        this.cases = cases;
        this.invitations = invitations;
        this.notifications = notifications;
        this.audit = audit;
        this.forms = forms;
        this.cleaners = cleaners;
    }

    private void validate(Member owner, Create body) {
        String writer = body.writer().email(), successor = body.successor().email();
        if (writer.equalsIgnoreCase(successor)) throw new BusinessException(SAME_PERSON);
        if (owner.email.equalsIgnoreCase(writer) || owner.email.equalsIgnoreCase(successor))
            throw new BusinessException(SELF_ASSIGNED);
        invitations.checkEmail(writer, owner.company);
        invitations.checkEmail(successor, owner.company);
        if (body.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
        Form standard = forms.source(owner, body.standardFormVersionNo());
        Map<String, Boolean> required = new HashMap<>();
        if (standard != null)
            for (var s : standard.sections())
                for (var q : s.questions()) required.put(q.id(), q.required());
        for (var q : body.questions())
            if (q.sourceQuestionId() != null) {
                Boolean locked = required.remove(q.sourceQuestionId());
                if (locked == null || locked && !q.required())
                    throw new BusinessException(STANDARD_QUESTION_LOCKED);
            }
        if (!required.isEmpty()) throw new BusinessException(STANDARD_QUESTION_LOCKED);
    }

    public Created create(String token, UUID key, Create body) {
        synchronized (sessions) {
            Member owner = sessions.current(token);
            owner.require("supervisor");
            return sessions.once(
                    owner,
                    "createCase",
                    key,
                    body,
                    () -> {
                        validate(owner, body);
                        Handover h = new Handover(cases.next(), owner, body, sessions.now());
                        audit.record(
                                owner,
                                owner.company.id(),
                                "access_granted",
                                h.id,
                                "handover_access",
                                owner.id);
                        var writer =
                                invitations.invite(
                                        owner,
                                        owner.company,
                                        body.writer().email(),
                                        body.writer().role(),
                                        h.id);
                        var successor =
                                invitations.invite(
                                        owner,
                                        owner.company,
                                        body.successor().email(),
                                        "successor",
                                        h.id);
                        cases.add(h);
                        return new Created(h.summary("supervisor"), List.of(writer, successor));
                    });
        }
    }

    public boolean canJoin(String id, String role, Member.Company company) {
        synchronized (sessions) {
            var h = cases.find(id);
            return h != null
                    && h.active(sessions.now())
                    && h.owner.company.equals(company)
                    && (role.equals("successor")
                            || !h.direct && role.equals(h.snapshot.writer().role()));
        }
    }

    public void join(String id, String role, Member m) {
        synchronized (sessions) {
            if (!canJoin(id, role, m.company)) throw new BusinessException(INVITATION_UNUSABLE);
            Handover h = cases.find(id);
            if (h.access.containsKey(m) || h.access.containsValue(role))
                throw new BusinessException(INVITATION_USED);
            String email =
                    role.equals("successor")
                            ? h.snapshot.successor().email()
                            : h.snapshot.writer().email();
            if (!m.email.equalsIgnoreCase(email))
                throw new BusinessException(INVITATION_EMAIL_MISMATCH);
            audit.record(m, m.company.id(), "access_granted", id, "handover_access", m.id);
            h.access.put(m, role);
            if (h.due != null && role.equals("successor")) remind(h, m);
        }
    }

    public List<CaseRole> roles(Member m) {
        synchronized (sessions) {
            return cases.all().stream()
                    .filter(h -> h.active(sessions.now()) && h.role(m) != null)
                    .map(h -> new CaseRole(h.id, h.role(m), h.status))
                    .toList();
        }
    }

    public List<Summary> list(String token) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            var result = new ArrayList<Summary>();
            for (Handover h : cases.all()) {
                if (!h.active(sessions.now())) continue;
                String role = h.role(m);
                if (role == null && m.has("company_admin") && m.company.equals(h.owner.company))
                    role = "company_admin";
                if (role != null) result.add(h.summary(role));
            }
            return result;
        }
    }

    private Handover visible(String id, Member m) {
        Handover h = cases.find(id);
        if (h == null || !h.active(sessions.now()) || h.role(m) == null)
            throw new BusinessException(NOT_FOUND);
        return h;
    }

    private Handover owned(String id, Member m) {
        var h = visible(id, m);
        if (h.owner != m) throw new BusinessException(FORBIDDEN);
        return h;
    }

    public Detail detail(String token, String id) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            Handover h = visible(id, m);
            boolean owner = m == h.owner, successor = h.role(m).equals("successor");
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
                                                            h.direct
                                                                    && !i.role()
                                                                            .equals("successor")))
                                    .toList()
                            : List.of();
            return new Detail(
                    h.summary(h.role(m)),
                    successor ? null : h.direct,
                    successor ? null : h.materialStatus,
                    participants,
                    successor ? List.of() : h.failures,
                    owner ? h.declaration(sessions.now()) : null);
        }
    }

    private void end(Handover h, Member actor, Member target) {
        audit.record(
                actor, h.owner.company.id(), "access_ended", h.id, "handover_access", target.id);
        if ("predecessor".equals(h.access.remove(target))) target.endAccess();
    }

    public Map<String, Object> change(String token, String id, UUID key, boolean direct) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            var h = owned(id, m);
            return sessions.once(
                    m,
                    (direct ? "direct/" : "declare/") + id,
                    key,
                    null,
                    () -> {
                        if (direct ? h.direct : h.declared != null)
                            return Map.of(
                                    "handover", h.summary("supervisor"), "notice", "already_done");
                        if (direct) {
                            if (h.status.equals("approval_pending"))
                                throw new BusinessException(APPROVAL_PENDING);
                            if (!h.status.equals("drafting"))
                                throw new BusinessException(HANDOVER_NOT_DRAFTING);
                            audit.record(m, m.company.id(), "direct_write", id, "handover", id);
                            for (Member target : List.copyOf(h.access.keySet()))
                                if (h.access.get(target).equals(h.snapshot.writer().role()))
                                    end(h, m, target);
                            h.direct = true;
                            invitations.revokeWriter(id);
                        } else {
                            var now = sessions.now();
                            if (h.approved == null) throw new BusinessException(NOT_APPROVED);
                            if (!h.declaration(now).canDeclare())
                                throw new BusinessException(CLOSE_WINDOW_PASSED);
                            h.declared = now;
                            h.due = now.plusDays(7);
                            schedule(h);
                        }
                        return Map.of("handover", h.summary("supervisor"));
                    });
        }
    }

    // 승인 서비스에서 같은 건의 상태 변경과 함께 호출한다.
    public void review(Member owner, String id, String status) {
        synchronized (sessions) {
            Handover h = owned(id, owner);
            if (h.status.equals("drafting") && status.equals("approval_pending")) {
                h.status = status;
                if (!h.direct)
                    notifyCase(
                            h, "approval_request", UUID.randomUUID().toString(), "승인 요청이 도착했습니다.");
            } else if (h.status.equals("approval_pending") && status.equals("drafting"))
                h.status = status;
            else if (h.status.equals("approval_pending") && status.equals("approved")) {
                audit.record(owner, owner.company.id(), "approved", id, "handover", id);
                if (h.direct)
                    audit.record(owner, owner.company.id(), "self_approved", id, "handover", id);
                h.status = status;
                h.approved = sessions.now();
                h.due = h.approved.plusMonths(1);
                schedule(h);
                notifyCase(h, "published", id, "인수인계서가 공개됐습니다. 패키지는 준비되면 따로 알려 드려요.");
            } else throw new BusinessException(ALREADY_CHANGED);
        }
    }

    // 문서·문의·패키지 서비스는 수신자 대신 사건 번호와 종류를 넘긴다.
    public void notifyCase(String company, String id, String kind, String event, String content) {
        synchronized (sessions) {
            Handover h = cases.find(id);
            if (h == null || !h.active(sessions.now()) || !h.owner.company.id().equals(company))
                throw new BusinessException(NOT_FOUND);
            notifyCase(h, kind, event, content);
        }
    }

    private void notifyCase(Handover h, String kind, String event, String content) {
        String role =
                switch (kind) {
                    case "approval_request", "inquiry", "package_failed" -> "supervisor";
                    case "rejection" -> h.snapshot.writer().role();
                    case "published", "package_ready", "knowledge_updated" -> "successor";
                    default -> throw new BusinessException(VALIDATION_FAILED);
                };
        if (role.equals("successor") && h.approved == null)
            throw new BusinessException(NOT_APPROVED);
        h.access.forEach(
                (member, assigned) -> {
                    if (assigned.equals(role) && !member.ended())
                        notifications.enqueue(
                                h.id + "/" + event,
                                kind,
                                h.id,
                                member,
                                member.email,
                                content,
                                sessions.now(),
                                null);
                });
    }

    private void schedule(Handover h) {
        notifications.cancel(h.id, true);
        h.access.forEach(
                (member, role) -> {
                    if (member == h.owner || role.equals("successor")) remind(h, member);
                });
    }

    private void remind(Handover h, Member m) {
        for (int days : new int[] {7, 1}) {
            var at = h.due.minusDays(days);
            if (at.isBefore(sessions.now().minusSeconds(1))) continue;
            notifications.enqueue(
                    h.id + "/" + at.toLocalDate(),
                    "deletion_notice",
                    h.id,
                    m,
                    m.email,
                    h.due + " 종료 전에 패키지를 받으세요",
                    at,
                    h.due);
        }
    }

    public void delete(String token, String id, UUID key) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            sessions.once(
                    m,
                    "delete/" + id,
                    key,
                    null,
                    () -> {
                        Handover h = owned(id, m);
                        if (h.approved != null) throw new BusinessException(ALREADY_APPROVED);
                        close(h, m, "before_approval");
                        return true;
                    });
        }
    }

    private void close(Handover h, Member actor, String reason) {
        var now = sessions.now();
        audit.record(actor, h.owner.company.id(), "deleted", h.id, "handover", h.id);
        for (Member target : List.copyOf(h.access.keySet())) end(h, actor, target);
        notifications.cancel(h.id, false);
        if (h.approved == null)
            for (String email :
                    List.of(h.snapshot.writer().email(), h.snapshot.successor().email()))
                notifications.enqueue(
                        h.id, "closed", null, null, email, "인수인계 건이 종료됐습니다.", now, now);
        invitations.remove(h.id);
        sessions.forgetCase(h.id);
        pending.add(
                new CaseCleanup.Closed(
                        h.owner.company.id(), h.id, reason, h.opened, h.approved, now));
        cases.remove(h.id);
    }

    @Scheduled(fixedDelay = 30000)
    public void expire() {
        synchronized (sessions) {
            for (Handover h : cases.all())
                if (!h.active(sessions.now()))
                    close(h, null, h.declared == null ? "deadline" : "declared");
        }
        for (int count = pending.size(); count > 0; count--) {
            var event = pending.remove();
            try {
                for (var cleaner : cleaners) cleaner.clean(event);
            } catch (RuntimeException e) {
                pending.add(event);
                LoggerFactory.getLogger(getClass()).warn("건 삭제 재시도 id={}", event.handoverId());
            }
        }
    }
}
