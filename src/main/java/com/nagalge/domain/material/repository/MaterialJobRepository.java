package com.nagalge.domain.material.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 자료 처리 작업(jobs의 material_process). 파일 하나가 작업 하나다.
 * 작업을 고르면서 바로 잠그고 값까지 돌려받아야(update ... returning) 해서 JdbcClient를 쓴다.
 */
@Repository
@RequiredArgsConstructor
public class MaterialJobRepository {
    public static final int MAX_ATTEMPTS = 3;

    // 아직 해결되지 않은 그래프 작업(JOB-03) 실패. 건의 완료를 막고, 수집 끝내기로 다시 접수할 대상이다.
    // 실패한 뒤 같은 자료의 정리가 성공했거나, 같은 자료를 모두 확인한 마무리 작업이 성공했으면 해결된 것으로 본다.
    private static final String UNRESOLVED_GRAPH_FAILURE = """
            failed.kind = 'graph_build' and failed.status = 'failed'
            and not exists (
                select 1 from jobs recovered
                where recovered.company_id = failed.company_id and recovered.handover_id = failed.handover_id
                  and recovered.kind = 'graph_build' and recovered.status = 'succeeded'
                  and recovered.finished_at > failed.finished_at
                  and recovered.target_type is not distinct from failed.target_type
                  and recovered.target_id is not distinct from failed.target_id
                  and not exists (
                      select 1 from jsonb_array_elements_text(failed.payload -> 'cleanupJobIds') as missed(id)
                      where not exists (
                          select 1 from jsonb_array_elements_text(recovered.payload -> 'cleanupJobIds') as checked(id)
                          join jobs checked_cleanup on checked_cleanup.id = cast(checked.id as bigint)
                          join jobs missed_cleanup on missed_cleanup.id = cast(missed.id as bigint)
                          where checked_cleanup.target_id = missed_cleanup.target_id
                      )
                  )
            )
            """;

    private final JdbcClient jdbcClient;

    // 지운 자료의 정리 작업에 남은 원본 위치
    public record LeftOriginal(
            long jobId,
            String storagePath
    ) {}

    // leaseToken: 이 작업을 맡고 있다는 표시. 다른 서버가 이어받으면 값이 바뀐다
    public record MaterialJob(
            long id,
            long companyId,
            long handoverId,
            long materialId,
            UUID roundKey,
            int attempts,
            UUID leaseToken
    ) {}

    // 실행 시각이 된 작업이나, 맡은 서버가 멈춰 시간이 지난 작업 하나를 맡는다
    public Optional<MaterialJob> claimNext(Duration lease) {
        return jdbcClient.sql("""
                        update jobs j
                        set status = 'running', attempts = j.attempts + 1, lease_token = gen_random_uuid(),
                            lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where j.id = (
                            select id from jobs
                            where kind = 'material_process' and target_type = 'material' and finished_at is null
                              and ((status = 'waiting' and run_at <= now())
                                   or (status = 'running' and lease_expires_at <= now()))
                            order by run_at, id limit 1
                            for update skip locked
                        )
                        returning j.id, j.company_id, j.handover_id, j.target_id as material_id, j.round_key,
                                  j.attempts, j.lease_token
                        """)
                .param("leaseMillis", lease.toMillis())
                .query(MaterialJob.class)
                .optional();
    }

    // 맡은 시간을 늘린다. 건이 종료됐거나 다른 서버가 이어받았으면 false
    public boolean renew(MaterialJob job, Duration lease) {
        return jdbcClient.sql("""
                        update jobs set lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("leaseMillis", lease.toMillis())
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // graphExtracted: 그래프 추출까지 끝났는지. 원본은 이 값이 있는 자료만 지운다
    public boolean succeed(MaterialJob job, boolean graphExtracted) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'succeeded', finished_at = now(), error_code = null,
                            lease_token = null, lease_expires_at = null,
                            payload = payload || jsonb_build_object('graphExtracted', :graphExtracted)
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("graphExtracted", graphExtracted)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // error_code가 있으면 건 화면에 실패로 보이므로 다시 시도할 때는 넣지 않는다
    public boolean retryLater(MaterialJob job, Duration delay) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', run_at = now() + :delayMillis * interval '1 millisecond',
                            lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("delayMillis", delay.toMillis())
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    public boolean fail(MaterialJob job, String errorCode) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'failed', finished_at = now(), error_code = :errorCode,
                            lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("errorCode", errorCode)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // 서버를 끄느라 멈춘 작업을 돌려놓는다. 시도한 횟수로 세지 않는다
    public void release(MaterialJob job) {
        jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', attempts = attempts - 1, lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update();
    }

    // API-025: 실패로 끝난 마지막 작업을 다시 대기시킨다. 회차는 그대로다
    public boolean requeueFailed(long companyId, long handoverId, long materialId) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', attempts = 0, error_code = null, run_at = now(), finished_at = null,
                            payload = payload || '{"retry": true}'
                        where status = 'failed' and id = (
                            select max(id) from jobs
                            where company_id = :companyId and handover_id = :handoverId
                              and kind = 'material_process' and target_type = 'material' and target_id = :materialId
                        )
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .update() == 1;
    }

    // [다시 시도]로 이미 대기하거나 처리하고 있는지
    public boolean isRetrying(long companyId, long handoverId, long materialId) {
        return jdbcClient.sql("""
                        select exists (
                            select 1 from jobs
                            where company_id = :companyId and handover_id = :handoverId
                              and kind = 'material_process' and target_type = 'material' and target_id = :materialId
                              and finished_at is null and payload @> '{"retry": true}'
                        )
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .query(Boolean.class)
                .single();
    }

    // API-023: 지운 자료를 그래프에서 정리하는 작업(JOB-03)을 접수한다.
    // storagePath: 원본도 지워야 하면 그 위치, 이미 지웠으면 null
    public void enqueueCleanup(long companyId, long handoverId, long materialId, UUID roundKey, String storagePath) {
        jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, target_type, target_id,
                                          round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'graph_build', 'waiting', 'material', :materialId,
                                :roundKey, :dedupeKey,
                                jsonb_strip_nulls(jsonb_build_object('storagePath', cast(:storagePath as text))))
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .param("roundKey", roundKey)
                .param("dedupeKey", companyId + "/" + handoverId + "/graph_build/material/" + materialId)
                .param("storagePath", storagePath)
                .update();
    }

    // 지운 파일의 처리 실패가 건 화면에 계속 남지 않게 한다. 지운 뒤에는 다시 시도할 방법이 없다
    public void clearErrorCode(long handoverId, long materialId) {
        jdbcClient.sql("""
                        update jobs set error_code = null
                        where handover_id = :handoverId and kind = 'material_process'
                          and target_type = 'material' and target_id = :materialId
                        """)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .update();
    }

    public List<LeftOriginal> findLeftOriginals(int limit) {
        return jdbcClient.sql("""
                        select id as job_id, payload ->> 'storagePath' as storage_path from jobs
                        where kind = 'graph_build' and target_type = 'material' and jsonb_exists(payload, 'storagePath')
                        order by id limit :limit
                        """)
                .param("limit", limit)
                .query(LeftOriginal.class)
                .list();
    }

    public void forgetOriginal(long jobId) {
        jdbcClient.sql("update jobs set payload = payload - 'storagePath' where id = :jobId")
                .param("jobId", jobId)
                .update();
    }

    // API-024: 해결되지 않은 그래프 작업 실패를 다시 대기시킨다. 다시 접수한 작업 수를 돌려준다.
    // 마무리 작업이 cleanupJobIds로 정리 작업을 가리키므로 새로 만들지 않고 같은 작업을 되살린다.
    // 마무리 작업은 정리와 파일 처리가 모두 성공한 뒤 releaseReadyGraphRebuilds가 실행 시각을 연다.
    public int requeueFailedGraphBuilds(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        update jobs failed
                        set status = 'waiting', attempts = 0, error_code = null, finished_at = null,
                            run_at = case when failed.target_type is null then cast('infinity' as timestamptz)
                                          else now() end
                        where failed.company_id = :companyId and failed.handover_id = :handoverId and
                        """ + UNRESOLVED_GRAPH_FAILURE)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .update();
    }

    // 끝나지 않은 자료 처리나 그래프 작업(JOB-03)이 있으면 처리 중으로 둔다.
    // 실패한 파일을 다른 파일로 바꿨으면 그 실패는 세지 않는다.
    // 그래프 작업은 회차를 가리지 않는다. 삭제한 자료가 그래프에 남았는데 완료로 바뀌면 안 된다.
    // 끝내 실패한 정리가 있으면 마무리 작업은 계속 기다리므로 실패를 먼저 확인한다. 이미 복구된 실패는 세지 않는다.
    // 이번에 처리 완료로 바뀌었으면 true
    public boolean settle(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        update handovers h
                        set material_status = case
                            when exists (
                                select 1 from handover_materials m where m.handover_id = h.id and m.status = 'pending'
                            ) then 'collecting'
                            when exists (
                                select 1 from handover_materials m where m.handover_id = h.id and m.status = 'failed'
                                  and not exists (
                                      select 1 from handover_materials r where r.replaces_material_id = m.id
                                  )
                            ) then 'failed'
                            when exists (
                                select 1 from jobs failed
                                where failed.company_id = h.company_id and failed.handover_id = h.id and
                                """ + UNRESOLVED_GRAPH_FAILURE + """
                            ) then 'failed'
                            when exists (
                                select 1 from jobs j where j.handover_id = h.id and j.kind = 'graph_build'
                                  and j.finished_at is null
                            ) then 'processing'
                            else 'completed'
                        end
                        where h.id = :handoverId and h.company_id = :companyId and h.material_status = 'processing'
                          and not exists (
                              select 1 from jobs j where j.handover_id = h.id and j.kind = 'material_process'
                                and j.finished_at is null
                          )
                        returning h.material_status = 'completed'
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }
}
