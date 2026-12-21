package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import org.springframework.data.jpa.repository.*;

import java.util.List;

public interface GoldenQuestionRepository extends JpaRepository<GoldenQuestion, Long> {
    // 전체 교체가 동시에 두 번 돌지 않게 표를 잠근다. 읽기는 막지 않는다
    @Modifying
    @Query(value = "lock table golden_questions in share row exclusive mode", nativeQuery = true)
    void lockForReplace();

    // API-052: 올린 순서(id)대로 돌려준다
    List<GoldenQuestion> findAllByOrderByIdAsc();

    List<GoldenQuestion> findByPurposeOrderByIdAsc(String purpose);

    long countByPurpose(String purpose);

    // API-055: 평가 문항을 복사하는 동안 골든셋 전체 교체(share row exclusive)를 막는다. 읽기는 막지 않는다
    @Modifying
    @Query(value = "lock table golden_questions in share mode", nativeQuery = true)
    void lockForCopy();

    // 사실 등록이 끝난 문항 = 필수 사실이 있는 문항
    long countByPurposeAndRequiredFactsIsNotNull(String purpose);

    List<GoldenQuestion> findByPurposeAndRequiredFactsIsNotNullOrderByIdAsc(String purpose);
}
