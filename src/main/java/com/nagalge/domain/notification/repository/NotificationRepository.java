package com.nagalge.domain.notification.repository;

import com.nagalge.domain.notification.entity.Notification;

import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
public class NotificationRepository {
    private final Map<String, Notification> notices = new LinkedHashMap<>();

    public void add(Notification n) {
        notices.putIfAbsent(n.key, n);
    }

    public Collection<Notification> all() {
        return notices.values();
    }

    public void remove(Notification n) {
        notices.remove(n.key, n);
    }
}
