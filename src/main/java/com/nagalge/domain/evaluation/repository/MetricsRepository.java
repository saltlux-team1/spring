package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.handover.entity.HandoverMetric;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** 운영 지표 집계 (METRIC-002). 건 이름·사람 이름·질문과 답은 읽지 않는다 */
public interface MetricsRepository extends Repository<HandoverMetric, Long> {

    /** 셀 것이 없는 지표는 null */
    interface HandoverTotals {
        Double getApprovalRate();
        Double getAvgWritingDays();
        Double getAvgRejections();
        Double getBetabotResolutionRate();
        Integer getBetabotP90Ms();
        Double getInquiryAnswerRate();
    }

    // 진행 중인 건과 종료된 건(handover_metrics)을 합친다. 종료한 건은 삭제 작업(JOB-09)이 끝날 때까지
    // 두 곳에 모두 있으므로, 숫자를 남긴 건은 진행 중인 건에서 빼야 두 번 세지 않는다.
    // 계산 도중 건이 종료돼도 어긋나지 않게 쿼리 하나로 읽는다
    @Query(value = """
            with live as (
                select h.id, h.opened_at, h.first_approved_at from handovers h
                where not h.is_evaluation
                  and not exists (select 1 from handover_metrics c where c.handover_id = h.id)
            ), cases as (
                select l.opened_at, l.first_approved_at,
                       (select count(*) from approval_requests r
                        where r.handover_id = l.id and r.status = 'rejected') as rejections
                from live l
                union all
                select opened_at, first_approved_at, rejection_count from handover_metrics
            ), answers as (
                select count(*) filter (where b.result = 'answered') as answered,
                       count(*) filter (where b.result = 'unknown') as unknown
                from betabot_messages b join live l on l.id = b.handover_id
                union all
                select sum(answered_count), sum(unknown_count) from handover_metrics
            ), responses as (
                select b.response_ms as ms from betabot_messages b join live l on l.id = b.handover_id
                where b.response_ms is not null
                union all
                select unnest(response_ms) from handover_metrics
            ), asked as (
                select count(*) as total, count(q.answered_at) as answered
                from inquiries q join live l on l.id = q.handover_id
                union all
                select sum(inquiry_count), sum(inquiry_answered_count) from handover_metrics
            )
            select (select cast(count(first_approved_at) as float8) / nullif(count(*), 0) from cases)
                       as "approvalRate",
                   (select cast(avg(extract(epoch from first_approved_at - opened_at) / 86400) as float8) from cases)
                       as "avgWritingDays",
                   (select cast(avg(rejections) as float8) from cases where first_approved_at is not null)
                       as "avgRejections",
                   (select cast(sum(answered) as float8) / nullif(sum(answered) + sum(unknown), 0) from answers)
                       as "betabotResolutionRate",
                   (select percentile_disc(0.9) within group (order by ms) from responses)
                       as "betabotP90Ms",
                   (select cast(sum(answered) as float8) / nullif(sum(total), 0) from asked)
                       as "inquiryAnswerRate"
            """, nativeQuery = true)
    HandoverTotals findHandoverTotals();

    // 가장 최근에 끝난 시험용 평가의 채점 평균 ÷ 5. 대상이 없거나 채점한 문항이 없으면 null.
    // record_failed는 채점을 마치고 LangSmith 기록만 실패한 실행이라 넣고, 중간에 멈춘 failed는 뺀다.
    // 비교 평가는 실제 서비스가 쓰는 graph 점수만 본다
    @Query(value = """
            select cast(avg(e.score) as float8) / 5 from eval_results e
            where e.search_mode = 'graph' and e.result = 'graded'
              and e.run_id = (select id from eval_runs
                              where purpose = 'test' and status in ('completed', 'record_failed')
                              order by finished_at desc nulls last, id desc limit 1)
            """, nativeQuery = true)
    Double findLatestTestAccuracy();
}
