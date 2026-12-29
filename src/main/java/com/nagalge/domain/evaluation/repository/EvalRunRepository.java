package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.data.jpa.repository.*;

import jakarta.persistence.LockModeType;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EvalRunRepository extends JpaRepository<EvalRun, Long> {
    boolean existsByStatus(String status);

    // API-057: 최근 실행부터
    List<EvalRun> findAllByOrderByStartedAtDescIdDesc();

    Optional<EvalRun> findByStartedByAndRequestKey(Long startedBy, UUID requestKey);

    // 평가 전용 건은 하나뿐이다 (handovers_one_evaluation)
    @Query(value = "select id from handovers where is_evaluation", nativeQuery = true)
    Optional<Long> findEvaluationHandoverId();

    // 평가 전용 건이 아직 없으면 평가 전용 회사와 함께 만든다. 구성원이 없어 어느 회사 화면에도 나오지 않는다
    @Query(value = """
            with c as (insert into companies (name, request_key) values ('평가 전용', gen_random_uuid()) returning id)
            insert into handovers (company_id, request_key, status, material_status, is_evaluation)
            select id, gen_random_uuid(), 'drafting', 'collecting', true from c
            returning id
            """, nativeQuery = true)
    Long createEvaluationHandover();

    @Query(value = "select company_id from handovers where id = :handoverId", nativeQuery = true)
    Long findCompanyId(long handoverId);

    // JOB-10: 실행권이 없거나 만료된 진행 중 실행 하나에 실행권을 건다. 다른 작업자가 잡고 있으면 건너뛴다
    @Query(value = """
            update eval_runs set lease_token = :lease, lease_expires_at = :until
            where id = (select id from eval_runs
                        where status = 'running' and (lease_expires_at is null or lease_expires_at < :now)
                        order by id limit 1 for update skip locked)
            returning id
            """, nativeQuery = true)
    Optional<Long> claimRun(UUID lease, OffsetDateTime now, OffsetDateTime until);

    // JOB-11: API-056 이 접수한 기록 실패 실행 중 실행권이 없거나 만료된 것 하나에 실행권을 건다
    @Query(value = """
            update eval_runs set lease_token = :lease, lease_expires_at = :until
            where id = (select id from eval_runs
                        where status = 'record_failed' and record_retry_pending
                          and (lease_expires_at is null or lease_expires_at < :now)
                        order by id limit 1 for update skip locked)
            returning id
            """, nativeQuery = true)
    Optional<Long> claimRecordRetry(UUID lease, OffsetDateTime now, OffsetDateTime until);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from EvalRun r where r.id = :id")
    Optional<EvalRun> lockById(Long id);

    // 평가 시작을 한 줄로 세운다. 진행 중 확인과 평가 전용 건 만들기가 겹치지 않게 한다
    // (pg_advisory_xact_lock 은 void 를 돌려줘 Hibernate 가 읽지 못하므로 1 로 감싼다)
    @Query(value = "select 1 from (select pg_advisory_xact_lock(hashtext('eval_runs.start'))) l",
            nativeQuery = true)
    Integer lockStart();
}
