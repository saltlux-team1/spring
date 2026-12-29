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

/** 감사 기록을 남기고 보여 준다 (API-060) */
@Service
@Transactional
@EnableScheduling
public class AuditService {
    public record Page(List<AuditLog> items, String nextCursor) {}

    private static final String DELETED = "deleted";
    private static final int RETENTION_YEARS = 1;    // 감사 기록을 보관하는 기간

    private final Sessions sessions;
    private final AuditRepository auditRepository;

    public AuditService(Sessions sessions, AuditRepository auditRepository) {
        this.sessions = sessions;
        this.auditRepository = auditRepository;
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
                && auditRepository.wasRecorded(
                        actor.company.id(), Long.valueOf(actor.id()), id, key, DELETED,
                        sessions.now().minusYears(RETENTION_YEARS));
    }

    public void record(Member actor, String company, String action, String handover, String type,
                       String target, UUID key) {
        if (actor != null && !actor.has(Member.SUPER_ADMIN) && !actor.company.id().equals(company)) {
            throw new BusinessException(FORBIDDEN);
        }
        try {
            auditRepository.saveAndFlush(
                    new AuditEntry(
                            sessions.now(),
                            company,
                            actor,
                            action,
                            handover,
                            type,
                            target,
                            // request_key는 비울 수 없다. 키 없는 기록은 기록마다 새 값을 쓴다
                            key == null ? UUID.randomUUID() : key));
        } catch (RuntimeException e) {
            throw new BusinessException(AUDIT_WRITE_FAILED);
        }
    }

    /** API-060 감사 기록 열람 */
    public Page list(
            String memberId,
            String company,
            OffsetDateTime from,
            OffsetDateTime to,
            String action,
            long cursor,
            int limit) {
        sessions.current(memberId).checkRole(Member.SUPER_ADMIN);
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException(INVALID_PERIOD);
        }
        var rows = auditRepository.before(cursor, company, action, from, to, PageRequest.of(0, limit + 1))
                .stream().map(AuditEntry::view).toList();
        return rows.size() > limit
                ? new Page(rows.subList(0, limit), rows.get(limit - 1).id())
                : new Page(rows, null);
    }
}
