package com.nagalge.domain.handover.repository;

import com.nagalge.domain.handover.entity.HandoverMetric;
import org.springframework.data.jpa.repository.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface HandoverMetricRepository extends JpaRepository<HandoverMetric, Long> {
    Optional<HandoverMetric> findByHandoverId(String handoverId);

    // METRIC-001: 건 데이터를 지우기 전에 반려·답변·문의 수를 옮겨 둔다
    @Modifying
    @Query(value = """
            insert into handover_metrics (company_id, handover_id, opened_at, first_approved_at, closed_at,
                                          rejection_count, answered_count, unknown_count, response_ms,
                                          inquiry_count, inquiry_answered_count)
            select h.company_id, h.id, h.opened_at, h.first_approved_at, :closedAt,
                   (select count(*) from approval_requests r where r.handover_id = h.id and r.status = 'rejected'),
                   (select count(*) from betabot_messages m where m.handover_id = h.id and m.result = 'answered'),
                   (select count(*) from betabot_messages m where m.handover_id = h.id and m.result = 'unknown'),
                   coalesce((select array_agg(m.response_ms order by m.id) from betabot_messages m
                             where m.handover_id = h.id and m.response_ms is not null), '{}'),
                   (select count(*) from inquiries q where q.handover_id = h.id),
                   (select count(*) from inquiries q where q.handover_id = h.id and q.answered_at is not null)
            from handovers h where h.company_id = :companyId and h.id = :handoverId
            """, nativeQuery = true)
    int capture(long companyId, long handoverId, OffsetDateTime closedAt);

    // JOB-14: 종료한 지 1년 지난 숫자가 있는 회사
    @Query(value = """
            select distinct company_id from handover_metrics where closed_at <= now() - interval '1 year'
            """, nativeQuery = true)
    List<Long> findCompanyIdsWithExpired();

    @Modifying
    @Query(value = """
            delete from handover_metrics where id in (
                select id from handover_metrics
                where company_id = :companyId and closed_at <= now() - interval '1 year'
                order by closed_at limit :limit for update skip locked)
            """, nativeQuery = true)
    int deleteExpired(long companyId, int limit);
}
