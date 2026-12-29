package com.nagalge.domain.handover.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** 건 종료 작업(jobs의 close, JOB-09). 건 하나에 작업 하나다 */
@Repository
@RequiredArgsConstructor
public class CloseJobRepository {
    // 종료 사유. 재시도해도 바뀌지 않는다
    public static final String BEFORE_APPROVAL = "before_approval";   // 승인 전 종료 (API-019)
    public static final String DECLARED = "declared";                 // 종료를 선언한 뒤 종료일이 됨
    public static final String DEADLINE = "deadline";                 // 선언 없이 1개월 기한이 됨

    private final JdbcClient jdbcClient;

    // tracesHandled: LangSmith 기록을 지웠거나 포기해 다시 부르지 않아도 되는지
    // leaseToken: 이 작업을 맡고 있다는 표시. 다른 서버가 이어받으면 값이 바뀐다
    public record CloseJob(
            long id,
            long companyId,
            long handoverId,
            String closeReason,
            boolean tracesHandled,
            int attempts,
            UUID leaseToken
    ) {}

    // 실행 시각이 된 작업이나, 맡은 서버가 멈춰 시간이 지난 작업 하나를 맡는다
    public Optional<CloseJob> claimNext(Duration lease) {
        return jdbcClient.sql("""
                        update jobs j
                        set status = 'running', attempts = j.attempts + 1, lease_token = gen_random_uuid(),
                            lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where j.id = (
                            select id from jobs
                            where kind = 'close' and finished_at is null
                              and ((status = 'waiting' and run_at <= now())
                                   or (status = 'running' and lease_expires_at <= now()))
                            order by run_at, id limit 1
                            for update skip locked
                        )
                        returning j.id, j.company_id, j.handover_id, j.payload ->> 'closeReason' as close_reason,
                                  j.payload ->> 'traces' is not null as traces_handled, j.attempts, j.lease_token
                        """)
                .param("leaseMillis", lease.toMillis())
                .query(CloseJob.class)
                .optional();
    }

    // LangSmith 단계의 결과(deleted, failed)를 남기고 맡은 시간을 늘린다. 다른 서버가 이어받았으면 false
    public boolean finishTraces(CloseJob job, String result, Duration lease) {
        return jdbcClient.sql("""
                        update jobs
                        set payload = payload || jsonb_build_object('traces', cast(:result as text)),
                            lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("result", result)
                .param("leaseMillis", lease.toMillis())
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // 접근은 이미 끝났으므로 error_code는 화면에 보이지 않고 운영자가 확인하는 데만 쓴다
    public boolean retryLater(CloseJob job, Duration delay, String errorCode) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', run_at = now() + :delayMillis * interval '1 millisecond',
                            error_code = :errorCode, lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("delayMillis", delay.toMillis())
                .param("errorCode", errorCode)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // 서버를 끄느라 멈춘 작업을 돌려놓는다. 시도한 횟수로 세지 않는다
    public void release(CloseJob job) {
        jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', attempts = attempts - 1, lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update();
    }

    // 종료한 건에서 기다리거나 돌던 작업을 멈춘다. 실행권을 비워 늦게 끝난 결과도 저장되지 않는다
    public void stopOthers(long companyId, long handoverId) {
        jdbcClient.sql("""
                        update jobs
                        set status = 'stopped', finished_at = now(), lease_token = null, lease_expires_at = null
                        where company_id = :companyId and handover_id = :handoverId
                          and kind <> 'close' and finished_at is null
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .update();
    }

    // 건마다 한 번만 접수한다. closeReason은 위 종료 사유 가운데 하나다
    public void enqueue(long companyId, long handoverId, String closeReason) {
        jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'close', 'waiting', gen_random_uuid(), :dedupeKey,
                                jsonb_build_object('closeReason', cast(:closeReason as text)))
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("dedupeKey", "close/" + handoverId)
                .param("closeReason", closeReason)
                .update();
    }
}
