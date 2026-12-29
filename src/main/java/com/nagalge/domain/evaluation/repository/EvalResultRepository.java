package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.EvalResult;
import org.springframework.data.jpa.repository.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface EvalResultRepository extends JpaRepository<EvalResult, Long> {
    List<EvalResult> findByRunIdOrderByIdAsc(Long runId);

    // JOB-10: 대기 문항을 id 순으로 하나씩. 중단 뒤에도 남은 대기 문항부터 이어 간다
    Optional<EvalResult> findFirstByRunIdAndResultOrderByIdAsc(Long runId, String result);

    interface RunProgress {
        Long getRunId();
        Long getDone();
        Long getTotal();
    }

    interface RunModeTotals {
        Long getRunId();
        String getSearchMode();
        Long getGraded();
        Long getScoreSum();
        Long getErrors();
        BigDecimal getCostUsd();
    }

    // API-057: 실행마다 모든 검색 방식의 결과가 나온 문항 수와 전체 문항 수
    @Query(value = """
            select run_id as "runId", count(*) filter (where not pending) as "done", count(*) as "total"
            from (select run_id, bool_or(result = 'pending') as pending
                  from eval_results group by run_id, question) q
            group by run_id
            """, nativeQuery = true)
    List<RunProgress> findProgressByRun();

    // API-057: 실행·검색 방식마다 채점한 문항 수와 점수 합, 오류 수, 비용
    @Query(value = """
            select run_id as "runId", search_mode as "searchMode",
                   count(*) filter (where result = 'graded') as "graded",
                   coalesce(sum(score) filter (where result = 'graded'), 0) as "scoreSum",
                   count(*) filter (where result = 'error') as "errors",
                   sum(cost_usd) as "costUsd"
            from eval_results group by run_id, search_mode
            """, nativeQuery = true)
    List<RunModeTotals> findTotalsByRunAndMode();
}
