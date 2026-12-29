package com.nagalge.domain.document.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** JOB-07 보완질문작업의 등록, 실행권, 결과 상태 */
@Repository
@RequiredArgsConstructor
public class FollowupJobRepository {

    private static final int MAX_ATTEMPTS = 3;
    private static final String REJECTION_TARGET = "approval_request";

    private final JdbcClient jdbcClient;

    /** 빈 필수 항목을 처리할 보완질문작업을 등록한다. 대상 항목은 실행할 때 조회한다. */
    public boolean enqueueForEmptyItems(long companyId, long handoverId, UUID roundKey) {
        // 같은 처리 회차에는 빈 항목 보완질문작업을 한 번만 등록한다.
        String dedupeKey = "followup:" + companyId + ":" + handoverId + ":empty:" + roundKey;
        return enqueue(companyId, handoverId, roundKey, null, dedupeKey);
    }

    /** 반려본 한 건을 처리할 보완질문작업을 등록한다. 반려 사유와 작성 항목은 실행할 때 조회한다. */
    public boolean enqueueForRejection(long companyId, long handoverId, long approvalRequestId) {
        // 같은 반려본에는 보완질문작업을 한 번만 등록한다.
        String dedupeKey = "followup:" + companyId + ":" + handoverId + ":rejection:" + approvalRequestId;
        return enqueue(companyId, handoverId, UUID.randomUUID(), approvalRequestId, dedupeKey);
    }

    private boolean enqueue(long companyId, long handoverId, UUID roundKey, Long approvalRequestId, String dedupeKey) {
        return jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, target_type, target_id,
                                          round_key, dedupe_key)
                        values (:companyId, :handoverId, 'followup', 'waiting', cast(:targetType as text),
                                cast(:targetId as bigint), :roundKey, :dedupeKey)
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("targetType", approvalRequestId == null ? null : REJECTION_TARGET)
                .param("targetId", approvalRequestId)
                .param("roundKey", roundKey)
                .param("dedupeKey", dedupeKey)
                .update() == 1;
    }

    /** 실행 시각이 된 대기 작업이나 실행권이 만료된 작업 한 건을 가져온다. */
    public Optional<ClaimedFollowupJob> claimNext(Duration leaseDuration) {
        long leaseMillis = leaseDuration.toMillis();
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("실행권 유효 시간은 1밀리초 이상이어야 합니다.");
        }

        UUID leaseToken = UUID.randomUUID();
        return jdbcClient.sql("""
                        with expired_job as (
                            select id from jobs
                            where kind = 'followup' and status = 'running' and finished_at is null
                              and lease_expires_at <= statement_timestamp() and attempts >= :maxAttempts
                            order by lease_expires_at, id
                            limit 1
                            for update skip locked
                        ), failed_job as (
                            update jobs as j
                            set status = 'failed', finished_at = statement_timestamp(),
                                error_code = 'FOLLOWUP_LEASE_EXPIRED', lease_token = null, lease_expires_at = null
                            from expired_job
                            where j.id = expired_job.id
                        ), next_job as (
                            select id from jobs
                            where kind = 'followup' and finished_at is null and attempts < :maxAttempts
                              and (
                                  (status = 'waiting' and run_at <= statement_timestamp())
                                  or (status = 'running' and lease_expires_at <= statement_timestamp())
                              )
                            order by case when status = 'waiting' then run_at else lease_expires_at end, id
                            limit 1
                            for update skip locked
                        )
                        update jobs as j
                        set status = 'running', attempts = j.attempts + 1,
                            lease_token = :leaseToken,
                            lease_expires_at = statement_timestamp() + :leaseMillis * interval '1 millisecond'
                        from next_job
                        where j.id = next_job.id
                        returning j.id, j.company_id, j.handover_id, j.target_id, j.attempts
                        """)
                .param("leaseToken", leaseToken)
                .param("leaseMillis", leaseMillis)
                .param("maxAttempts", MAX_ATTEMPTS)
                .query((rs, rowNum) -> new ClaimedFollowupJob(
                        rs.getLong("id"),
                        rs.getLong("company_id"),
                        rs.getLong("handover_id"),
                        rs.getObject("target_id", Long.class),
                        rs.getInt("attempts"),
                        leaseToken))
                .optional();
    }

    /** 현재 실행권을 가진 실행기만 작업을 성공으로 마칠 수 있다. */
    public boolean markSucceeded(long jobId, UUID leaseToken) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'succeeded', finished_at = statement_timestamp(),
                            error_code = null, lease_token = null, lease_expires_at = null
                        where id = :jobId and kind = 'followup' and status = 'running'
                          and finished_at is null and lease_token = :leaseToken
                          and lease_expires_at > clock_timestamp()
                        """)
                .param("jobId", jobId)
                .param("leaseToken", leaseToken)
                .update() == 1;
    }

    /** 일시 오류는 총 세 번까지 시도하고, 그 외에는 작업을 실패로 마친다. */
    public boolean recordFailure(long jobId, UUID leaseToken, String errorCode, boolean retryable) {
        return jdbcClient.sql("""
                        update jobs
                        set status = case when :retryable and attempts < :maxAttempts then 'waiting' else 'failed' end,
                            run_at = case
                                when :retryable and attempts = 1 then statement_timestamp() + interval '30 seconds'
                                when :retryable and attempts = 2 then statement_timestamp() + interval '2 minutes'
                                else run_at
                            end,
                            finished_at = case
                                when :retryable and attempts < :maxAttempts then null
                                else statement_timestamp()
                            end,
                            error_code = :errorCode, lease_token = null, lease_expires_at = null
                        where id = :jobId and kind = 'followup' and status = 'running'
                          and finished_at is null and lease_token = :leaseToken
                          and lease_expires_at > clock_timestamp()
                        """)
                .param("jobId", jobId)
                .param("leaseToken", leaseToken)
                .param("errorCode", errorCode)
                .param("retryable", retryable)
                .param("maxAttempts", MAX_ATTEMPTS)
                .update() == 1;
    }

    /** 실행권을 얻은 작업 */
    public record ClaimedFollowupJob(
            long id,
            long companyId,
            long handoverId,
            Long approvalRequestId,         // 빈 항목을 처리하는 작업이면 null, 반려본을 처리하면 그 번호
            int attempts,
            UUID leaseToken
    ) {}
}
