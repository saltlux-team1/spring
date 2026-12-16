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

import java.time.OffsetDateTime;
import java.util.*;

@Service
public class NotificationService {
    private final Sessions sessions;
    private final NotificationRepository notices;
    private final ObjectProvider<CaseAccess> access;
    private final ObjectProvider<MailSender> sender;
    private long sequence;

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
        synchronized (sessions) {
            String key = event + ":" + kind + ":" + email;
            notices.add(
                    new Notification(
                            key,
                            Long.toString(++sequence),
                            member == null ? null : member.id,
                            caseId,
                            kind,
                            when,
                            due,
                            "rejection".equals(kind) ? content : null,
                            new Mail(email, kind, content, UUID.randomUUID().toString())));
        }
    }

    public void cancel(String id, boolean remindersOnly) {
        synchronized (sessions) {
            notices.all()
                    .removeIf(
                            n ->
                                    id.equals(n.caseId)
                                            && (!remindersOnly
                                                    || n.kind.equals("deletion_notice")
                                                            && n.sendAt.isAfter(sessions.now())));
        }
    }

    public void revokeInvite(String invitation) {
        synchronized (sessions) {
            notices.all().removeIf(n -> n.key.startsWith("invite/" + invitation + "/"));
        }
    }

    private boolean visible(Notification n, Member m) {
        return !m.ended() && m.id.equals(n.memberId) && !n.sendAt.isAfter(sessions.now());
    }

    public List<View> list(String token) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            return notices.all().stream()
                    .filter(n -> visible(n, m))
                    .sorted(Comparator.comparing((Notification n) -> n.sendAt).reversed())
                    .map(n -> n.view(n.caseId != null && access.getObject().canSee(m, n.caseId)))
                    .toList();
        }
    }

    public void read(String token, String id) {
        synchronized (sessions) {
            Member m = sessions.current(token);
            Notification n =
                    notices.all().stream()
                            .filter(x -> x.id.equals(id) && visible(x, m))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new BusinessException(
                                                    com.nagalge.global.exception.ErrorCode
                                                            .NOT_FOUND));
            if (n.readAt == null) n.readAt = sessions.now();
        }
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void deliver() {
        synchronized (sessions) {
            notices.all()
                    .removeIf(
                            n ->
                                    n.kind.equals("invitation")
                                            && !n.sendAt.plusHours(24).isAfter(sessions.now()));
        }
        MailSender gateway = sender.getIfAvailable();
        if (gateway == null) return;
        List<Notification> batch;
        synchronized (sessions) {
            batch =
                    notices.all().stream()
                            .filter(n -> n.mail != null && !n.nextAttempt.isAfter(sessions.now()))
                            .limit(50)
                            .toList();
        }
        for (Notification n : batch) {
            Mail mail;
            synchronized (sessions) {
                if (!notices.all().contains(n)
                        || n.mail == null
                        || n.nextAttempt.isAfter(sessions.now())) continue;
                mail = n.mail;
                n.attempts++;
                n.nextAttempt = sessions.now().plusMinutes(n.attempts == 1 ? 5 : 30);
            }
            try {
                gateway.send(mail);
            } catch (RuntimeException ex) {
                if (n.attempts < 3) continue;
                LoggerFactory.getLogger(getClass()).warn("메일 발송 최종 실패 id={}", n.id);
            }
            synchronized (sessions) {
                n.mail = null;
                if (n.kind.equals("closed")) notices.remove(n);
            }
        }
    }
}
