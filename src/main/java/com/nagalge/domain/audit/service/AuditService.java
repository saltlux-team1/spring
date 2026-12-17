package com.nagalge.domain.audit.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.entity.*;
import org.springframework.data.domain.PageRequest;
import com.nagalge.domain.audit.repository.AuditRepository;
import com.nagalge.global.exception.BusinessException;

import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

@Service
@Transactional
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
        record(actor, company, action, handover, type, target, null);
    }

    public boolean wasDeleted(Member actor, String id, UUID key) {
        return actor.company != null
                && logs.existsByCompanyIdAndActorMemberIdAndHandoverIdAndRequestKeyAndActionAndOccurredAtAfter(
                        actor.company.id(), actor.id(), id, key, "deleted", sessions.now().minusYears(1));
    }

    public void record(Member actor, String company, String action, String handover, String type,
                       String target, UUID key) {
        if (actor != null && !actor.has("super_admin") && !actor.company.id().equals(company))
            throw new BusinessException(FORBIDDEN);
        try {
            logs.saveAndFlush(
                    new AuditEntry(
                            sessions.now(),
                            company,
                            actor == null ? null : actor.id(),
                            actor == null ? null : actor.email,
                            action,
                            handover,
                            type,
                            target, key));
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
        var rows = logs.before(cursor, company, action, from, to, PageRequest.of(0, limit + 1))
                .stream().map(AuditEntry::view).toList();
        return rows.size() > limit
                ? new Page(rows.subList(0, limit), rows.get(limit - 1).id())
                : new Page(rows, null);
    }
}
