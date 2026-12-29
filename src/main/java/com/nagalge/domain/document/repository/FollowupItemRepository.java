package com.nagalge.domain.document.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** JOB-07 보완질문작업이 처리할 항목과 반려 사유를 조회하고, 채운 글과 질문을 저장한다 */
@Repository
@RequiredArgsConstructor
public class FollowupItemRepository {

    private final JdbcClient jdbcClient;

    public boolean isDrafting(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select count(*) from handovers
                        where company_id = :companyId and id = :handoverId and status = 'drafting'
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Long.class)
                .single() == 1;
    }

    /** 작업본 항목 전부를 문항 순서대로 가져온다. */
    public List<Item> findItems(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select w.id, w.question_id, q.question_text, q.is_required, w.content, w.lock_version
                        from work_items w
                        join handover_questions q on q.handover_id = w.handover_id and q.id = w.question_id
                        where w.company_id = :companyId and w.handover_id = :handoverId
                        order by q.section_order, q.question_order
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query((rs, rowNum) -> new Item(
                        rs.getLong("id"),
                        rs.getLong("question_id"),
                        rs.getString("question_text"),
                        rs.getBoolean("is_required"),
                        rs.getString("content"),
                        rs.getInt("lock_version")))
                .list();
    }

    /** 건의 가장 최근 승인 요청이 이 반려본일 때만 사유를 돌려준다. */
    public Optional<String> findCurrentRejectReason(long companyId, long handoverId, long approvalRequestId) {
        return jdbcClient.sql("""
                        select r.reject_reason from approval_requests r
                        where r.company_id = :companyId and r.handover_id = :handoverId and r.id = :approvalRequestId
                          and r.status = 'rejected' and btrim(r.reject_reason) <> ''
                          and not exists (select 1 from approval_requests newer
                                          where newer.handover_id = r.handover_id and newer.request_no > r.request_no)
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("approvalRequestId", approvalRequestId)
                .query(String.class)
                .optional();
    }

    /** 저장이 끝날 때까지 건 상태가 바뀌지 않게 잠근다. 작성 중이 아니면 false. */
    public boolean lockDrafting(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select id from handovers
                        where company_id = :companyId and id = :handoverId and status = 'drafting'
                        for update
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    /** AI에 보낸 뒤로 바뀌지 않은 항목이면 잠그고 true, 작성자가 고쳤으면 false. */
    public boolean lockIfUnchanged(long companyId, long handoverId, Item item) {
        return jdbcClient.sql("""
                        select id from work_items
                        where company_id = :companyId and handover_id = :handoverId and id = :itemId
                          and lock_version = :lockVersion and content = :content
                        for update
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("itemId", item.id())
                .param("lockVersion", item.lockVersion())
                .param("content", item.content())
                .query(Long.class)
                .optional()
                .isPresent();
    }

    /** 빈 항목을 자료 내용으로 채운다. 출처 중 하나라도 지금 쓸 수 없으면 아무것도 바꾸지 않고 false. */
    public boolean fill(long companyId, long handoverId, Item item, String content, List<Long> chunkIds) {
        if (countUsableChunks(companyId, handoverId, chunkIds) != chunkIds.size()) return false;
        if (!updateEmptyItem(companyId, handoverId, item, content)) return false;

        for (Long chunkId : chunkIds) {
            createSource(companyId, handoverId, item.id(), chunkId);
        }
        // 근거로 채운 항목은 질문 목록에 남기지 않는다 (ASK-002)
        deleteWaitingQuestion(companyId, handoverId, item.questionId());

        return true;
    }

    // 저장이 끝날 때까지 자료 조각이 지워지지 않게 잠그고 센다
    private int countUsableChunks(long companyId, long handoverId, List<Long> chunkIds) {
        return jdbcClient.sql("""
                        select c.id from chunks c
                        join handover_materials m on m.handover_id = c.handover_id and m.id = c.material_id
                        where c.company_id = :companyId and c.handover_id = :handoverId
                          and c.id in (:chunkIds) and m.status = 'succeeded'
                        for key share of c
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("chunkIds", chunkIds)
                .query(Long.class)
                .list()
                .size();
    }

    // 그 사이 글이 생겼거나 항목이 바뀌었으면 false
    private boolean updateEmptyItem(long companyId, long handoverId, Item item, String content) {
        return jdbcClient.sql("""
                        update work_items
                        set content = :content, source_type = 'material', lock_version = lock_version + 1,
                            updated_by = null, updated_at = now()
                        where company_id = :companyId and handover_id = :handoverId and id = :itemId
                          and lock_version = :lockVersion and btrim(content) = ''
                        """)
                .param("content", content)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("itemId", item.id())
                .param("lockVersion", item.lockVersion())
                .update() == 1;
    }

    private void createSource(long companyId, long handoverId, long itemId, long chunkId) {
        jdbcClient.sql("""
                        insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                        values (:companyId, :handoverId, :itemId, :chunkId, 'content')
                        on conflict (work_item_id, chunk_id, target) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("itemId", itemId)
                .param("chunkId", chunkId)
                .update();
    }

    private void deleteWaitingQuestion(long companyId, long handoverId, long questionId) {
        jdbcClient.sql("""
                        delete from followup_questions
                        where company_id = :companyId and handover_id = :handoverId
                          and question_id = :questionId and status = 'waiting'
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("questionId", questionId)
                .update();
    }

    /** 같은 문항에 답 대기 질문이 이미 있으면 그대로 두고 새로 만들지 않는다. */
    public void ask(long companyId, long handoverId, Item item, String question) {
        jdbcClient.sql("""
                        insert into followup_questions
                            (company_id, handover_id, question_id, question_text, "trigger", status)
                        values (:companyId, :handoverId, :questionId, :question, :trigger, 'waiting')
                        on conflict (handover_id, question_id) where status = 'waiting' do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("questionId", item.questionId())
                .param("question", question)
                .param("trigger", item.isEmpty() ? "empty_item" : "rejection")
                .update();
    }

    /** 작성자가 항목을 직접 채우면 그 문항의 답 대기 질문을 답함으로 바꾼다. 대기 질문이 없으면 아무것도 안 바뀐다. */
    public void markAnswered(long companyId, long handoverId, long questionId, long memberId, OffsetDateTime now) {
        jdbcClient.sql("""
                        update followup_questions
                        set status = 'answered', answered_by = :memberId, answered_at = :now
                        where company_id = :companyId and handover_id = :handoverId
                          and question_id = :questionId and status = 'waiting'
                        """)
                .param("memberId", memberId)
                .param("now", now)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("questionId", questionId)
                .update();
    }

    /** 보완질문작업이 다루는 작업본 항목 */
    public record Item(
            long id,
            long questionId,
            String name,
            boolean required,
            String content,
            int lockVersion                 // AI가 답하는 동안 작성자가 고쳤는지 저장 직전에 비교한다
    ) {
        public boolean isEmpty() {
            return content.isBlank();
        }
    }
}
