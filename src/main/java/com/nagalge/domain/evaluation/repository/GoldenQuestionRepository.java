package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import org.springframework.data.jpa.repository.*;

import java.util.List;

public interface GoldenQuestionRepository extends JpaRepository<GoldenQuestion, Long> {
    // 전체 교체(API-051)·문항 수정(API-053)이 겹치지 않게 표를 잠근다. 읽기는 막지 않는다
    @Modifying
    @Query(value = "lock table golden_questions in share row exclusive mode", nativeQuery = true)
    void lockForReplace();

    // API-052: 올린 순서(id)대로 돌려준다
    List<GoldenQuestion> findAllByOrderByIdAsc();

    List<GoldenQuestion> findByPurposeOrderByIdAsc(String purpose);

    long countByPurpose(String purpose);

    // API-053: 용도와 상관없이 같은 질문을 가진 다른 문항이 있는지
    boolean existsByQuestionAndIdNot(String question, Long id);

    // API-054: 이미 없으면 아무 일도 하지 않는다. 동시에 지워도 오류가 나지 않게 한 문장으로 지운다
    @Modifying
    @Query("delete from GoldenQuestion q where q.id = :id")
    void deleteQuestion(long id);

    // API-055: 평가 문항을 복사하는 동안 골든셋 전체 교체(share row exclusive)를 막는다. 읽기는 막지 않는다
    @Modifying
    @Query(value = "lock table golden_questions in share mode", nativeQuery = true)
    void lockForCopy();

    // 사실 등록이 끝난 문항 = 필수 사실이 있는 문항
    long countByPurposeAndRequiredFactsIsNotNull(String purpose);

    List<GoldenQuestion> findByPurposeAndRequiredFactsIsNotNullOrderByIdAsc(String purpose);
}
