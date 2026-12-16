package com.nagalge.domain.audit.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.entity.AuditLog;
import com.nagalge.domain.audit.repository.AuditRepository;
import com.nagalge.global.exception.BusinessException;

import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.*;

@Service
@EnableScheduling
public class AuditService {
    public record Page(List<AuditLog> items, String nextCursor) {}

    private final Sessions sessions;
    private final AuditRepository logs;

    public AuditService(Sessions sessions, AuditRepository logs) {
        this.sessions = sessions;
        this.logs = logs;
    }

    public void record(
            Member actor,
            String company,
            String action,
            String handover,
            String type,
            String target) {
        if (actor != null && !actor.has("super_admin") && !actor.company.id().equals(company))
            throw new BusinessException(FORBIDDEN);
        try {
            logs.append(
                    new AuditLog(
                            logs.next(),
                            sessions.now(),
                            company,
                            actor == null ? null : actor.id,
                            actor == null ? null : actor.email,
                            action,
                            handover,
                            type,
                            target));
        } catch (RuntimeException e) {
            throw new BusinessException(AUDIT_WRITE_FAILED);
        }
    }

    @Scheduled(fixedDelay = 3600000)
    public void purge() {
        logs.expire(sessions.now());
    }

    public Page read(
            String token,
            String company,
            OffsetDateTime from,
            OffsetDateTime to,
            String action,
            long cursor,
            int limit) {
        sessions.current(token).require("super_admin");
        if (from != null && to != null && from.isAfter(to))
            throw new BusinessException(INVALID_PERIOD);
        purge();
        var rows =
                logs.before(cursor).stream()
                        .filter(e -> company == null || company.equals(e.companyId()))
                        .filter(e -> action == null || action.equals(e.action()))
                        .filter(e -> from == null || !e.occurredAt().isBefore(from))
                        .filter(e -> to == null || !e.occurredAt().isAfter(to))
                        .limit(limit + 1L)
                        .toList();
        return rows.size() > limit
                ? new Page(rows.subList(0, limit), rows.get(limit - 1).id())
                : new Page(rows, null);
    }
}
