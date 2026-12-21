package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.EvalRun;
import org.springframework.data.jpa.repository.*;

public interface EvalRunRepository extends JpaRepository<EvalRun, Long> {
    boolean existsByStatus(String status);

    // 평가 시작을 한 줄로 세운다. 진행 중 확인과 평가 전용 건 만들기가 겹치지 않게 한다
    // (pg_advisory_xact_lock 은 void 를 돌려줘 Hibernate 가 읽지 못하므로 1 로 감싼다)
    @Query(value = "select 1 from (select pg_advisory_xact_lock(hashtext('eval_runs.start'))) l",
            nativeQuery = true)
    Integer lockStart();
}
