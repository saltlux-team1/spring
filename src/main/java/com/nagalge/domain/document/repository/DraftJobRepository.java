package com.nagalge.domain.document.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JOB-06 초안작성작업의 등록, 실행권, 결과 상태 */
@Repository
@RequiredArgsConstructor
public class DraftJobRepository {

    private static final int MAX_ATTEMPTS = 3;

    private final JdbcClient jdbcClient;

    /** 회차의 문항과 확정 값을 저장하고 초안작성작업을 새로 등록한 경우 true를 반환한다. */
    public boolean enqueue(long companyId, long handoverId, UUID roundKey, JsonNode payload) {
        if (payload == null || !payload.path("questions").isArray() || !payload.path("confirmedValues").isArray()) {
            throw new IllegalArgumentException("초안작성작업의 입력에는 문항과 확정 값 목록이 필요합니다.");
        }

        // 같은 회사, 인수인계 건, 처리 회차에는 초안작성작업을 한 번만 등록한다.
        String dedupeKey = "draft:" + companyId + ":" + handoverId + ":" + roundKey;

        return jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'draft', 'waiting', :roundKey, :dedupeKey,
                                cast(:payload as jsonb))
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("roundKey", roundKey)
                .param("dedupeKey", dedupeKey)
                .param("payload", payload.toString())
                .update() == 1;
    }

    /** 실행 시각이 된 대기 작업이나 실행권이 만료된 작업 한 건을 가져온다. */
    public Optional<ClaimedDraftJob> claimNext(Duration leaseDuration) {
        long leaseMillis = leaseDuration.toMillis();    // 실행기가 작업 한 건을 맡고 있다고 인정하는 시간
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("실행권 유효 시간은 1밀리초 이상이어야 합니다.");
        }

        UUID leaseToken = UUID.randomUUID();
        return jdbcClient.sql("""
                        with expired_job as (
                            select id from jobs
                            where kind = 'draft' and status = 'running' and finished_at is null
                              and lease_expires_at <= statement_timestamp() and attempts >= :maxAttempts
                            order by lease_expires_at, id
                            limit 1
                            for update skip locked
                        ), failed_job as (
                            update jobs as j
                            set status = 'failed', finished_at = statement_timestamp(),
                                error_code = 'DRAFT_LEASE_EXPIRED', lease_token = null, lease_expires_at = null
                            from expired_job
                            where j.id = expired_job.id
                        ), next_job as (
                            select id from jobs
                            where kind = 'draft' and finished_at is null and attempts < :maxAttempts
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
                        returning j.id, j.company_id, j.handover_id, j.round_key, j.attempts
                        """)
                .param("leaseToken", leaseToken)
                .param("leaseMillis", leaseMillis)
                .param("maxAttempts", MAX_ATTEMPTS)
                .query((rs, rowNum) -> new ClaimedDraftJob(
                        rs.getLong("id"),
                        rs.getLong("company_id"),
                        rs.getLong("handover_id"),
                        rs.getObject("round_key", UUID.class),
                        rs.getInt("attempts"),
                        leaseToken))
                .optional();
    }

    /** 작업을 등록할 때 저장한 입력. 실행권이 끝났거나 건이 작성 중이 아니면 비어 있다 */
    public Optional<String> findPayload(ClaimedDraftJob job) {
        return jdbcClient.sql("""
                        select j.payload::text from jobs j
                        join handovers h on h.company_id = j.company_id and h.id = j.handover_id
                        where j.id = :jobId and j.company_id = :companyId and j.handover_id = :handoverId
                          and j.round_key = :roundKey and j.kind = 'draft' and j.status = 'running'
                          and j.lease_token = :leaseToken and j.lease_expires_at > clock_timestamp()
                          and h.status = 'drafting'
                        """)
                .param("jobId", job.id())
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("roundKey", job.roundKey())
                .param("leaseToken", job.leaseToken())
                .query(String.class)
                .optional();
    }

    /** AI에 보낸 문항 번호. 실행권이 끝났거나, 새 초안작성작업이나 작업본이 이미 있으면 빈 목록이다 */
    public List<String> findRequestedQuestionIds(ClaimedDraftJob job) {
        return jdbcClient.sql("""
                        select question->>'questionId' from jobs j
                        cross join lateral jsonb_array_elements(j.payload->'questions') as question
                        where j.id = :jobId and j.company_id = :companyId and j.handover_id = :handoverId
                          and j.round_key = :roundKey and j.kind = 'draft' and j.status = 'running'
                          and j.lease_token = :leaseToken and j.lease_expires_at > clock_timestamp()
                          and not exists (select 1 from jobs newer where newer.handover_id = j.handover_id
                                          and newer.kind = 'draft' and newer.id > j.id)
                          and not exists (select 1 from work_items w where w.handover_id = j.handover_id)
                        """)
                .param("jobId", job.id())
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("roundKey", job.roundKey())
                .param("leaseToken", job.leaseToken())
                .query(String.class)
                .list();
    }

    /** 현재 실행권을 가진 실행기만 작업을 성공으로 마칠 수 있다. */
    public boolean markSucceeded(long jobId, UUID leaseToken) {
        return jdbcClient.sql("""
                        update jobs
                        set status = 'succeeded', finished_at = statement_timestamp(),
                            error_code = null, lease_token = null, lease_expires_at = null
                        where id = :jobId and kind = 'draft' and status = 'running'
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
                        where id = :jobId and kind = 'draft' and status = 'running'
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
    public record ClaimedDraftJob(
            long id,
            long companyId,
            long handoverId,
            UUID roundKey,
            int attempts,
            UUID leaseToken
    ) {}
}
