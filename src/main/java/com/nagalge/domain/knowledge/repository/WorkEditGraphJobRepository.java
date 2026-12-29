package com.nagalge.domain.knowledge.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;

/** JOB-05에서 작업본 수정 버전의 등록과 실행 결과를 관리한다. */
@Repository
@RequiredArgsConstructor
public class WorkEditGraphJobRepository {
    private final JdbcClient jdbcClient;

    public void enqueue(long companyId, long handoverId, long workItemId, int savedVersion) {
        jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, target_type, target_id,
                                          round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'graph_update', 'waiting', 'work_item', :workItemId,
                                gen_random_uuid(), :dedupeKey, jsonb_build_object('savedVersion', cast(:savedVersion as int)))
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("workItemId", workItemId)
                .param("dedupeKey", "graph-update:work-item:" + workItemId + ":" + savedVersion)
                .param("savedVersion", savedVersion)
                .update();
    }

    public Optional<Long> lockNextHandoverJob() {
        // 수정·종료와 같은 순서로 건부터 잠근다. 다른 실행기가 맡은 건은 건너뛴다.
        return jdbcClient.sql("""
                        select job.id from jobs job
                        join handovers handover on handover.id = job.handover_id and handover.company_id = job.company_id
                        where job.kind = 'graph_update' and job.target_type = 'work_item'
                          and job.status = 'waiting' and job.run_at <= now() and job.finished_at is null
                        order by job.run_at, job.id
                        limit 1 for no key update of handover skip locked
                        """)
                .query(Long.class)
                .optional();
    }

    public Optional<WorkEditJob> start(long id) {
        // 건을 잠그기 직전에 다른 실행기가 완료한 작업인지 다시 확인한다.
        return jdbcClient.sql("""
                        update jobs set status = 'running', attempts = attempts + 1
                        where id = :id and status = 'waiting' and run_at <= now() and finished_at is null
                        returning id, company_id, handover_id, target_id as work_item_id,
                                  (payload ->> 'savedVersion')::int as saved_version, attempts
                        """)
                .param("id", id)
                .query(WorkEditJob.class)
                .optional();
    }

    public void markSucceeded(long id) {
        jdbcClient.sql("""
                        update jobs set status = 'succeeded', finished_at = now(), error_code = null
                        where id = :id
                        """)
                .param("id", id)
                .update();
    }

    public void recordFailure(long id, String code, Duration retryAfter) {
        jdbcClient.sql("""
                        update jobs set status = case when :retry then 'waiting' else 'failed' end,
                            run_at = case when :retry then now() + :delaySeconds * interval '1 second' else run_at end,
                            finished_at = case when :retry then null else now() end, error_code = :code
                        where id = :id
                        """)
                .param("id", id)
                .param("code", code)
                .param("retry", retryAfter != null)
                .param("delaySeconds", retryAfter == null ? 0L : retryAfter.toSeconds())
                .update();
    }

    public record WorkEditJob(
            long id,
            long companyId,
            long handoverId,
            long workItemId,
            int savedVersion,
            int attempts
    ) {}
}
