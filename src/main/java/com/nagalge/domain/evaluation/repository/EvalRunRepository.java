package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.data.jpa.repository.*;

import java.util.UUID;

public interface EvalRunRepository extends JpaRepository<EvalRun, Long> {
    boolean existsByStatus(String status);

    EvalRun findByStartedByAndRequestKey(Long startedBy, UUID requestKey);

    // 평가 전용 건은 하나뿐이다 (handovers_one_evaluation)
    @Query(value = "select id from handovers where is_evaluation", nativeQuery = true)
    Long findEvaluationHandoverId();

    // 평가 전용 건이 아직 없으면 평가 전용 회사와 함께 만든다. 구성원이 없어 어느 회사 화면에도 나오지 않는다
    @Query(value = """
            with c as (insert into companies (name, request_key) values ('평가 전용', gen_random_uuid()) returning id)
            insert into handovers (company_id, request_key, status, material_status, is_evaluation)
            select id, gen_random_uuid(), 'drafting', 'collecting', true from c
            returning id
            """, nativeQuery = true)
    Long createEvaluationHandover();

    // 평가 시작을 한 줄로 세운다. 진행 중 확인과 평가 전용 건 만들기가 겹치지 않게 한다
    // (pg_advisory_xact_lock 은 void 를 돌려줘 Hibernate 가 읽지 못하므로 1 로 감싼다)
    @Query(value = "select 1 from (select pg_advisory_xact_lock(hashtext('eval_runs.start'))) l",
            nativeQuery = true)
    Integer lockStart();
}
