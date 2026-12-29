package com.nagalge.domain.knowledge.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** JOB-03 그래프 정리 작업을 가져오고 실행 결과를 남긴다. 등록은 자료 삭제(API-023)와 수집 끝내기(API-024)가 한다. */
@Repository
@RequiredArgsConstructor
public class GraphRebuildJobRepository {
    private final JdbcClient jdbcClient;

    public Optional<Long> lockNextHandoverJob() {
        // 자료 처리·종료와 같은 순서로 건부터 잠근다. 다른 실행기가 맡은 건은 건너뛴다.
        return jdbcClient.sql("""
                        select job.id from jobs job
                        join handovers handover on handover.id = job.handover_id and handover.company_id = job.company_id
                        where job.kind = 'graph_build' and job.status = 'waiting'
                          and job.run_at <= now() and job.finished_at is null
                        order by job.run_at, job.id
                        limit 1 for no key update of handover skip locked
                        """)
                .query(Long.class)
                .optional();
    }

    public Optional<GraphRebuildJob> start(long id) {
        // 건을 잠그기 직전에 다른 실행기가 완료한 작업인지 다시 확인한다.
        return jdbcClient.sql("""
                        update jobs set status = 'running', attempts = attempts + 1
                        where id = :id and status = 'waiting' and run_at <= now() and finished_at is null
                        returning id, company_id, handover_id, target_id as material_id, attempts
                        """)
                .param("id", id)
                .query(GraphRebuildJob.class)
                .optional();
    }

    /** 마무리 작업이 확인할 삭제 자료. 수집 끝내기가 payload에 묶어 둔 정리 작업에서 찾는다. */
    public List<String> findDeletedMaterialIds(GraphRebuildJob job) {
        return jdbcClient.sql("""
                        select distinct cast(cleanup.target_id as text) from jobs rebuild
                        cross join lateral jsonb_array_elements_text(rebuild.payload -> 'cleanupJobIds') as dependency(id)
                        join jobs cleanup on cleanup.id = cast(dependency.id as bigint)
                          and cleanup.company_id = rebuild.company_id and cleanup.handover_id = rebuild.handover_id
                          and cleanup.kind = 'graph_build' and cleanup.target_type = 'material'
                        where rebuild.id = :id
                        """)
                .param("id", job.id())
                .query(String.class)
                .list();
    }

    /** 정리가 이미 실패한 뒤에 수집을 끝낸 건. 더 실행할 작업이 없어 상태를 다시 계산할 계기가 없다. */
    public Optional<StalledHandover> lockNextStalledHandover() {
        return jdbcClient.sql("""
                        select handover.id as handover_id, handover.company_id from handovers handover
                        where handover.material_status = 'processing'
                          and exists (
                              select 1 from jobs job
                              where job.handover_id = handover.id and job.kind = 'graph_build' and job.status = 'failed'
                          )
                          and not exists (
                              select 1 from jobs job
                              where job.handover_id = handover.id and job.kind = 'material_process'
                                and job.finished_at is null
                          )
                        order by handover.id
                        limit 1 for no key update of handover skip locked
                        """)
                .query(StalledHandover.class)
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

    // error_code가 있으면 건 화면에 실패로 보이므로 다시 시도할 때는 넣지 않는다
    public void retryLater(long id, Duration delay) {
        jdbcClient.sql("""
                        update jobs set status = 'waiting', run_at = now() + :delaySeconds * interval '1 second'
                        where id = :id
                        """)
                .param("delaySeconds", delay.toSeconds())
                .param("id", id)
                .update();
    }

    public void markFailed(long id, String code) {
        jdbcClient.sql("""
                        update jobs set status = 'failed', finished_at = now(), error_code = :code
                        where id = :id
                        """)
                .param("code", code)
                .param("id", id)
                .update();
    }

    public record GraphRebuildJob(
            long id,
            long companyId,
            long handoverId,
            Long materialId,    // 정리할 자료. 회차 마무리 작업이면 null
            int attempts
    ) {}

    public record StalledHandover(long handoverId, long companyId) {}
}
