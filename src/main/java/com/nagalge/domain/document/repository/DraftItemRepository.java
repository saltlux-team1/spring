package com.nagalge.domain.document.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 초안작성작업의 결과를 작업본 항목과 출처로 저장한다 (JOB-06) */
@Repository
@RequiredArgsConstructor
public class DraftItemRepository {

    private final JdbcClient jdbcClient;

    /** 저장이 끝날 때까지 건 상태가 바뀌지 않게 잠근다. 작성 중이 아니면 false */
    public boolean lockDrafting(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select h.id from handovers h
                        where h.company_id = :companyId and h.id = :handoverId and h.status = 'drafting'
                        for update
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    /** 지금 건 양식의 문항 번호를 문항 순서대로 가져온다 */
    public List<Long> findQuestionIds(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select id from handover_questions
                        where company_id = :companyId and handover_id = :handoverId
                        order by section_order, question_order
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Long.class)
                .list();
    }

    /** 문항의 작업본 항목을 만들고 그 번호를 돌려준다. 초안이 빈 글이면 sourceType은 null이다 */
    public long createItem(long companyId, long handoverId, long questionId, String content, String sourceType) {
        return jdbcClient.sql("""
                        insert into work_items
                            (company_id, handover_id, question_id, draft_content, content, source_type)
                        values (:companyId, :handoverId, :questionId, :content, :content, :sourceType)
                        returning id
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("questionId", questionId)
                .param("content", content)
                .param("sourceType", sourceType)
                .query(Long.class)
                .single();
    }

    /** 항목의 출처를 저장한다. 이 건에서 지금 쓸 수 있는 자료 조각이 아니면 저장하지 않고 false */
    public boolean createSource(long companyId, long handoverId, long itemId, long chunkId) {
        return jdbcClient.sql("""
                        insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                        select c.company_id, c.handover_id, :itemId, c.id, 'content'
                        from chunks c
                        join handover_materials m on m.handover_id = c.handover_id and m.id = c.material_id
                        where c.company_id = :companyId and c.handover_id = :handoverId
                          and c.id = :chunkId and m.status = 'succeeded'
                        """)
                .param("itemId", itemId)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("chunkId", chunkId)
                .update() == 1;
    }
}
