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

/** 웹 알림을 보여 주고 (API-050, 067) 알림 메일을 접수하고 보낸다 (JOB-12) */
@Service
@Transactional
public class NotificationService {
    private final Sessions sessions;
    private final NotificationRepository notificationRepository;
    private final ObjectProvider<CaseAccess> caseAccessProvider;
    private final ObjectProvider<MailSender> mailSenderProvider;
    private final InvitationRepository invitationRepository;
    private final InviteTokens inviteTokens;

    public NotificationService(
            Sessions sessions,
            NotificationRepository notificationRepository,
            ObjectProvider<CaseAccess> caseAccessProvider,
            ObjectProvider<MailSender> mailSenderProvider,
            InvitationRepository invitationRepository,
            InviteTokens inviteTokens) {
        this.invitationRepository = invitationRepository;
        this.inviteTokens = inviteTokens;
        this.sessions = sessions;
        this.notificationRepository = notificationRepository;
        this.caseAccessProvider = caseAccessProvider;
        this.mailSenderProvider = mailSenderProvider;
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
        notificationRepository.enqueue(companyId, key, member == null ? null : member.id(), email, kind, caseId,
                invitationId, when, due);
    }

    public void cancel(String id, boolean remindersOnly) {
        notificationRepository.cancel(id, remindersOnly, sessions.now());
    }

    public void revokeInvite(String invitation) {
        notificationRepository.deleteByInvitationId(invitation);
    }

    private boolean isVisible(Notification notification, Member member) {
        return !member.isEnded()
                && member.id().equals(notification.memberId)
                && !notification.sendAt.isAfter(sessions.now());
    }

    /** API-050 내 웹 알림 조회 */
    public List<View> list(String memberId) {
        Member member = sessions.current(memberId);
        return notificationRepository
                .findByMemberIdAndSendAtLessThanEqualOrderBySendAtDesc(member.id(), sessions.now()).stream()
                .filter(notification -> isVisible(notification, member))
                .map(notification -> notification.view(notification.caseId != null
                        && caseAccessProvider.getObject().canSee(member, notification.caseId)))
                .toList();
    }

    /** API-067 알림 읽음 표시 */
    public void markRead(String memberId, String id) {
        Member member = sessions.current(memberId);
        Notification notification =
                notificationRepository.findById(Sessions.parseId(id))
                        .filter(found -> isVisible(found, member))
                        .orElseThrow(() -> new BusinessException(com.nagalge.global.exception.ErrorCode.NOT_FOUND));
        if (notification.readAt == null) notification.readAt = sessions.now();
    }

    // 초대 메일은 저장하지 않은 링크 토큰을 초대 번호와 보낸 시각으로 다시 만든다
    private Mail mail(Notification n) {
        Mail mail = n.mail();
        if (!n.kind.equals("invitation")) return mail;
        var invitation =
                n.invitationId == null
                        ? null
                        : invitationRepository.findById(Long.valueOf(n.invitationId)).orElse(null);
        if (invitation == null) return null;
        return mail.withContent(
                invitation.company.name() + "\n/invitations/" + inviteTokens.token(invitation));
    }

    @Scheduled(fixedDelayString = "${nagalge.delivery.interval:5000}", initialDelayString = "${nagalge.delivery.interval:5000}")
    public void deliver() {
        notificationRepository.deleteByKindAndSendAtLessThanEqual("invitation", sessions.now().minusHours(24));
        MailSender gateway = mailSenderProvider.getIfAvailable();
        if (gateway == null) return;
        for (var n : notificationRepository.claim(sessions.now())) {
            Mail mail = mail(n);
            if (mail == null) {
                // 초대가 지워져 링크를 만들 수 없음
                notificationRepository.delete(n);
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
            if (n.kind.equals("closed")) notificationRepository.delete(n);
        }
    }
}
