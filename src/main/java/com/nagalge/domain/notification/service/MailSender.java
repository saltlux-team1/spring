package com.nagalge.domain.notification.service;

import com.nagalge.domain.notification.entity.Notification.Mail;

@FunctionalInterface
public interface MailSender {
    void send(Mail mail);
}
