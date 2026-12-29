package com.nagalge.domain.document.repository;

import com.nagalge.domain.document.entity.WorkItem;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Optional;

/** 작업본을 보여 줄 때 다른 기능의 테이블(양식 문항, 작업)을 읽는다. 저장은 하지 않는다 */
public interface WorkDocumentQueryRepository extends Repository<WorkItem, Long> {

    // 건 양식 문항 한 줄
    interface QuestionRow {
        Long getQuestionId();
        Integer getSectionOrder();
        String getSectionName();
        Integer getQuestionOrder();
        String getQuestionText();
        Boolean getRequired();
    }

    // HandoverQuestion에 getter가 없어서 JPQL로 필요한 칸만 꺼냄
    @Query("""
            select q.id as questionId,
                   q.sectionOrder as sectionOrder,
                   q.sectionName as sectionName,
                   q.questionOrder as questionOrder,
                   q.questionText as questionText,
                   q.required as required
            from HandoverQuestion q
            where q.handover.id = :handoverId
            order by q.sectionOrder, q.questionOrder
            """)
    List<QuestionRow> findQuestions(Long handoverId);

    // 가장 최근 AI 초안 작업의 상태 (waiting, running, succeeded, failed). 없으면 빈 값
    @Query(value = """
            select status from jobs
            where handover_id = :handoverId and kind = 'draft'
            order by id desc
            limit 1
            """, nativeQuery = true)
    Optional<String> findLatestDraftStatus(long handoverId);
}
