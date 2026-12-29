package com.nagalge.domain.audit.repository;

import com.nagalge.domain.audit.entity.AuditEntry;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.domain.Pageable;
import java.time.OffsetDateTime;
import java.util.List;

public interface AuditRepository extends JpaRepository<AuditEntry, Long> {
    @Query("""
            select a from AuditEntry a where a.id < :cursor
              and (:company is null or a.companyId = :company)
              and (:action is null or a.action = :action)
              and a.occurredAt >= coalesce(:start, a.occurredAt)
              and a.occurredAt <= coalesce(:end, a.occurredAt)
            order by a.id desc
            """)
    List<AuditEntry> before(long cursor, String company, String action, OffsetDateTime start,
                            OffsetDateTime end, Pageable page);

    @Query("""
            select count(a) > 0 from AuditEntry a
            where a.companyId = :companyId and a.actor.id = :actorId and a.handoverId = :handoverId
              and a.requestKey = :key and a.action = :action and a.occurredAt > :cutoff
            """)
    boolean wasRecorded(String companyId, Long actorId, String handoverId, java.util.UUID key, String action,
                        OffsetDateTime cutoff);

    // JOB-14: 1년 지난 기록이 있는 회사
    @Query(value = """
            select distinct company_id from audit_logs where occurred_at <= now() - interval '1 year'
            """, nativeQuery = true)
    List<Long> findCompanyIdsWithExpired();

    // 기한은 audit_logs_guard 트리거와 같은 식으로 비교한다. 다르면 2월 29일 기록에서 트리거가 삭제를 막는다
    @Modifying
    @Query(value = """
            delete from audit_logs where id in (
                select id from audit_logs
                where company_id = :companyId and occurred_at <= now() - interval '1 year'
                order by occurred_at limit :limit for update skip locked)
            """, nativeQuery = true)
    int deleteExpired(long companyId, int limit);
}
