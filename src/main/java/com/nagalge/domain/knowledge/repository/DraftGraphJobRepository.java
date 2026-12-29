package com.nagalge.domain.knowledge.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** JOB-05 최신본 확정과 다시 확정의 반영을 회차 단위로 관리한다. */
@Repository
@RequiredArgsConstructor
public class DraftGraphJobRepository {
    private final JdbcClient jdbcClient;

    public boolean enqueue(long companyId, long handoverId, UUID roundKey, JsonNode payload) {
        return jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'graph_update', 'waiting', :roundKey, :dedupeKey,
                                cast(:payload as jsonb))
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("roundKey", roundKey)
                .param("dedupeKey", "graph-update:draft:" + companyId + ":" + handoverId + ":" + roundKey)
                .param("payload", payload.toString())
                .update() == 1;
    }

    public Optional<DraftGraphJob> startNext() {
        // 작업본 수정·건 종료와 같은 순서로 건부터 잠근다. 실행 중에는 다른 작업이 같은 건을 바꾸지 못한다.
        return jdbcClient.sql("""
                        with next_job as (
                            select pending.id, handover.status = 'drafting' as drafting,
                                   pending.dedupe_key like 'graph-update:reconfirm:%' as reconfirming
                            from jobs pending
                            join handovers handover on handover.company_id = pending.company_id
                              and handover.id = pending.handover_id
                            where pending.kind = 'graph_update' and pending.target_type is null
                              and (pending.dedupe_key like 'graph-update:draft:%'
                                   or pending.dedupe_key like 'graph-update:reconfirm:%')
                              and pending.status = 'waiting' and pending.run_at <= now() and pending.finished_at is null
                            order by pending.run_at, pending.id
                            limit 1 for no key update of handover skip locked
                        )
                        update jobs job set status = 'running', attempts = attempts + 1
                        from next_job where job.id = next_job.id and job.status = 'waiting'
                          and job.run_at <= now() and job.finished_at is null
                        returning job.id, job.company_id, job.handover_id, job.round_key, job.payload::text as payload,
                                  job.attempts, next_job.drafting, next_job.reconfirming
                        """)
                .query(DraftGraphJob.class)
                .optional();
    }

    public void markSucceeded(long id) {
        jdbcClient.sql("""
                        update jobs set status = 'succeeded', finished_at = now(), error_code = null where id = :id
                        """)
                .param("id", id)
                .update();
    }

    // 재시도 중에는 실패 코드를 남기지 않는다. 건 화면에서는 아직 처리 중이기 때문이다.
    public void retryLater(long id, Duration delay) {
        jdbcClient.sql("""
                        update jobs set status = 'waiting', run_at = now() + :delaySeconds * interval '1 second'
                        where id = :id
                        """)
                .param("id", id)
                .param("delaySeconds", delay.toSeconds())
                .update();
    }

    public void markFailed(long id, String code) {
        jdbcClient.sql("""
                        update jobs set status = 'failed', finished_at = now(), error_code = :code where id = :id
                        """)
                .param("id", id)
                .param("code", code)
                .update();
    }

    public record DraftGraphJob(
            long id,
            long companyId,
            long handoverId,
            UUID roundKey,
            String payload,
            int attempts,
            boolean drafting,
            boolean reconfirming
    ) {}
}
