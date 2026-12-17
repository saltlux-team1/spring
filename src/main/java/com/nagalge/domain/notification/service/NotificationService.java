package com.nagalge.domain.notification.service;

import com.nagalge.domain.account.entity.Member;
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

    public NotificationService(
            Sessions sessions,
            NotificationRepository notices,
            ObjectProvider<CaseAccess> access,
            ObjectProvider<MailSender> sender) {
        this.sessions = sessions;
        this.notices = notices;
        this.access = access;
        this.sender = sender;
    }

    public void enqueue(
            String event,
            String kind,
            String caseId,
            Member member,
            String email,
            String content,
            OffsetDateTime when,
            OffsetDateTime due) {
        String key = event + ":" + kind + ":" + email;
        notices.enqueue(key, member == null ? null : member.id(), caseId, kind, when, due,
                "rejection".equals(kind) ? content : null, email, content, UUID.randomUUID().toString());
    }

    public void cancel(String id, boolean remindersOnly) {
        notices.cancel(id, remindersOnly, sessions.now());
    }

    public void revokeInvite(String invitation) {
        notices.deleteByKeyStartingWith("invite/" + invitation + "/");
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

    @Scheduled(fixedDelayString = "${nagalge.delivery.interval:5000}", initialDelayString = "${nagalge.delivery.interval:5000}")
    public void deliver() {
        notices.deleteByKindAndSendAtLessThanEqual("invitation", sessions.now().minusHours(24));
        MailSender gateway = sender.getIfAvailable();
        if (gateway == null) return;
        for (var n : notices.claim(sessions.now())) {
            n.attempts++;
            n.nextAttempt = sessions.now().plusMinutes(n.attempts == 1 ? 5 : 30);
            try {
                gateway.send(n.mail());
            } catch (RuntimeException ex) {
                if (n.attempts < 3) continue;
                LoggerFactory.getLogger(getClass()).warn("메일 발송 최종 실패 id={}", n.id());
            }
            n.finish();
            if (n.kind.equals("closed")) notices.delete(n);
        }
    }
}
