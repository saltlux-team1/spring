package com.nagalge.domain.notification.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.InvitationRepository;
import com.nagalge.domain.account.service.*;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.entity.Notification.*;
import com.nagalge.domain.notification.repository.NotificationRepository;
import com.nagalge.global.exception.BusinessException;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

@Service
@Transactional
public class NotificationService {
    private final Sessions sessions;
    private final NotificationRepository notices;
    private final ObjectProvider<CaseAccess> access;
    private final ObjectProvider<MailSender> sender;
    private final InvitationRepository invitations;
    private final InviteTokens tokens;

    public NotificationService(
            Sessions sessions,
            NotificationRepository notices,
            ObjectProvider<CaseAccess> access,
            ObjectProvider<MailSender> sender,
            InvitationRepository invitations,
            InviteTokens tokens) {
        this.invitations = invitations;
        this.tokens = tokens;
        this.sessions = sessions;
        this.notices = notices;
        this.access = access;
        this.sender = sender;
    }

    public void enqueue(
            String companyId,
            String event,
            String kind,
            String caseId,
            String invitationId,
            Member member,
            String email,
            OffsetDateTime when,
            OffsetDateTime due) {
        email = email.toLowerCase(Locale.ROOT);
        String key = event + ":" + kind + ":" + email;
        notices.enqueue(companyId, key, member == null ? null : member.id(), email, kind, caseId,
                invitationId, when, due);
    }

    public void cancel(String id, boolean remindersOnly) {
        notices.cancel(id, remindersOnly, sessions.now());
    }

    public void revokeInvite(String invitation) {
        notices.deleteByInvitationId(invitation);
    }

    private boolean visible(Notification n, Member m) {
        return !m.ended() && m.id().equals(n.memberId) && !n.sendAt.isAfter(sessions.now());
    }

    public List<View> list(String token) {
        Member m = sessions.current(token);
        return notices.findByMemberIdAndSendAtLessThanEqualOrderBySendAtDesc(m.id(), sessions.now()).stream()
                .filter(n -> visible(n, m))
                .map(n -> n.view(n.caseId != null && access.getObject().canSee(m, n.caseId)))
                .toList();
    }

    public void read(String token, String id) {
        Member m = sessions.current(token);
        Notification n =
                notices.findById(Sessions.parseId(id))
                        .filter(x -> visible(x, m))
                        .orElseThrow(() -> new BusinessException(com.nagalge.global.exception.ErrorCode.NOT_FOUND));
        if (n.readAt == null) n.readAt = sessions.now();
    }

    // 초대 메일은 저장하지 않은 링크 토큰을 초대 번호와 보낸 시각으로 다시 만든다
    private Mail mail(Notification n) {
        Mail mail = n.mail();
        if (!n.kind.equals("invitation")) return mail;
        var invitation =
                n.invitationId == null ? null : invitations.findById(Long.valueOf(n.invitationId)).orElse(null);
        if (invitation == null) return null;
        return mail.withContent(invitation.company.name() + "\n/invitations/" + tokens.token(invitation));
    }

    @Scheduled(fixedDelayString = "${nagalge.delivery.interval:5000}", initialDelayString = "${nagalge.delivery.interval:5000}")
    public void deliver() {
        notices.deleteByKindAndSendAtLessThanEqual("invitation", sessions.now().minusHours(24));
        MailSender gateway = sender.getIfAvailable();
        if (gateway == null) return;
        for (var n : notices.claim(sessions.now())) {
            Mail mail = mail(n);
            if (mail == null) {
                // 초대가 지워져 링크를 만들 수 없음
                notices.delete(n);
                continue;
            }
            n.attempts++;
            n.nextAttempt = sessions.now().plusMinutes(n.attempts == 1 ? 5 : 30);
            boolean sent = true;
            try {
                gateway.send(mail);
            } catch (RuntimeException ex) {
                if (n.attempts < 3) continue;
                sent = false;
                LoggerFactory.getLogger(getClass()).warn("메일 발송 최종 실패 id={}", n.id());
            }
            n.finish(sent);
            if (n.kind.equals("closed")) notices.delete(n);
        }
    }
}
