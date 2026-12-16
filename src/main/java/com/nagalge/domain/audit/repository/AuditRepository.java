package com.nagalge.domain.audit.repository;

import com.nagalge.domain.audit.entity.AuditLog;

import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.*;

@Repository
public class AuditRepository {
    private final NavigableMap<Long, AuditLog> entries = new TreeMap<>();
    private long sequence;

    public synchronized String next() {
        return Long.toString(++sequence);
    }

    public synchronized void append(AuditLog log) {
        if (entries.putIfAbsent(Long.valueOf(log.id()), log) != null)
            throw new IllegalStateException();
    }

    public synchronized List<AuditLog> before(long cursor) {
        return List.copyOf(entries.headMap(cursor, false).descendingMap().values());
    }

    public synchronized void expire(OffsetDateTime now) {
        entries.values().removeIf(e -> !e.occurredAt().plusYears(1).isAfter(now));
    }
}
