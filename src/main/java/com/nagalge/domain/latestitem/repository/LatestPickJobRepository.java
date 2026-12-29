package com.nagalge.domain.latestitem.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * 최신본 고르기 작업(jobs의 latest_pick). 자료 처리가 완료될 때마다 건에 하나씩 등록한다.
 * 작업을 고르면서 바로 잠그고 값까지 돌려받아야(update ... returning) 해서 JdbcClient를 쓴다.
 */
@Repository
@RequiredArgsConstructor
public class LatestPickJobRepository {
    public static final int MAX_ATTEMPTS = 3;
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    private final JdbcClient jdbcClient;

    // leaseToken: 이 작업을 맡고 있다는 표시. 다른 서버가 이어받으면 값이 바뀐다
    public record LatestPickJob(
            long id,
            long companyId,
            long handoverId,
            int attempts,
            UUID leaseToken
    ) {}

    // 건의 처리 상태가 완료로 바뀌는 트랜잭션에서 부르므로 완료 한 번에 하나만 등록된다
    public void enqueue(long companyId, long handoverId) {
        clearOldErrors(companyId, handoverId);
        UUID round = UUID.randomUUID();
        jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key)
                        values (:companyId, :handoverId, 'latest_pick', 'waiting', :round, :dedupeKey)
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("round", round)
                .param("dedupeKey", companyId + "/" + handoverId + "/latest_pick/" + round)
                .update();
    }

    // 새로 고르기 시작하면 지난 실패는 끝난 일이다. error_code가 남으면 건 화면에 계속 실패로 보인다
    private void clearOldErrors(long companyId, long handoverId) {
        jdbcClient.sql("""
                        update jobs set error_code = null
                        where company_id = :companyId and handover_id = :handoverId
                          and kind = 'latest_pick' and error_code is not null
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .update();
    }

    // 실행 시각이 된 작업이나, 맡은 서버가 멈춰 시간이 지난 작업 하나를 맡는다
    public Optional<LatestPickJob> claimNext(Duration lease) {
        return jdbcClient.sql("""
                        update jobs j
                        set status = 'running', attempts = j.attempts + 1, lease_token = gen_random_uuid(),
                            lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where j.id = (
                            select id from jobs
                            where kind = 'latest_pick' and finished_at is null
                              and ((status = 'waiting' and run_at <= now())
                                   or (status = 'running' and lease_expires_at <= now()))
                            order by run_at, id limit 1
                            for update skip locked
                        )
                        returning j.id, j.company_id, j.handover_id, j.attempts, j.lease_token
                        """)
                .param("leaseMillis", lease.toMillis())
                .query(LatestPickJob.class)
                .optional();
    }

    // 맡은 시간을 늘린다. 건이 종료됐거나 다른 서버가 이어받았으면 false
    public boolean renew(LatestPickJob job, Duration lease) {
        return jdbcClient.sql("""
                        update jobs set lease_expires_at = now() + :leaseMillis * interval '1 millisecond'
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("leaseMillis", lease.toMillis())
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update() == 1;
    }

    // 자료를 더 올려 처리 상태가 바뀌었거나 더 나중에 등록한 작업이 있으면 이 작업의 결과는 낡았다
    public boolean isCurrent(LatestPickJob job) {
        return jdbcClient.sql("""
                        select exists (
                            select 1 from handovers h
                            where h.id = :handoverId and h.company_id = :companyId and h.material_status = 'completed'
                              and not exists (
                                  select 1 from jobs newer
                                  where newer.handover_id = h.id and newer.kind = 'latest_pick' and newer.id > :id
                              )
                        )
                        """)
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("id", job.id())
                .query(Boolean.class)
                .single();
    }

    // 가장 나중에 등록한 작업의 상태. 등록한 적이 없으면 비어 있다
    public Optional<String> findLatestStatus(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select status from jobs
                        where company_id = :companyId and handover_id = :handoverId and kind = 'latest_pick'
                        order by id desc limit 1
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(String.class)
                .optional();
    }

    public void succeed(LatestPickJob job) {
        finish(job, SUCCEEDED, null);
    }

    public void fail(LatestPickJob job, String errorCode) {
        finish(job, FAILED, errorCode);
    }

    // 결과가 필요 없어진 작업을 실패로 보이지 않게 끝낸다. 이미 종료됐거나 넘어간 작업은 바꾸지 않는다
    public void stop(LatestPickJob job) {
        finish(job, "stopped", null);
    }

    // errorCode: 실패가 아니면 null
    private void finish(LatestPickJob job, String status, String errorCode) {
        jdbcClient.sql("""
                        update jobs
                        set status = :status, finished_at = now(), error_code = :errorCode,
                            lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("status", status)
                .param("errorCode", errorCode)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update();
    }

    // error_code가 있으면 건 화면에 실패로 보이므로 다시 시도할 때는 넣지 않는다
    public void retryLater(LatestPickJob job, Duration delay) {
        jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', run_at = now() + :delayMillis * interval '1 millisecond',
                            lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("delayMillis", delay.toMillis())
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update();
    }

    // 서버를 끄느라 멈춘 작업을 돌려놓는다. 시도한 횟수로 세지 않는다
    public void release(LatestPickJob job) {
        jdbcClient.sql("""
                        update jobs
                        set status = 'waiting', attempts = attempts - 1, lease_token = null, lease_expires_at = null
                        where id = :id and status = 'running' and lease_token = :leaseToken
                        """)
                .param("id", job.id())
                .param("leaseToken", job.leaseToken())
                .update();
    }
}
