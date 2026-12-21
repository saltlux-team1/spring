package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.EvalResult;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EvalResultRepository extends JpaRepository<EvalResult, Long> {
    List<EvalResult> findByRunIdOrderByIdAsc(Long runId);

    // JOB-10: 대기 문항을 id 순으로 하나씩. 중단 뒤에도 남은 대기 문항부터 이어 간다
    EvalResult findFirstByRunIdAndResultOrderByIdAsc(Long runId, String result);
}
