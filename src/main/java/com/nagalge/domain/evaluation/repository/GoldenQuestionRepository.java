package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import org.springframework.data.jpa.repository.*;

public interface GoldenQuestionRepository extends JpaRepository<GoldenQuestion, Long> {
    // 전체 교체가 동시에 두 번 돌지 않게 표를 잠근다. 읽기는 막지 않는다
    @Modifying
    @Query(value = "lock table golden_questions in share row exclusive mode", nativeQuery = true)
    void lockForReplace();
}
