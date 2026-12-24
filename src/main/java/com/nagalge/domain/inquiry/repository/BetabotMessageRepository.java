package com.nagalge.domain.inquiry.repository;

import com.nagalge.domain.inquiry.entity.BetabotMessage;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface BetabotMessageRepository extends JpaRepository<BetabotMessage, Long> {

    BetabotMessage findByHandoverIdAndMemberIdAndClientQuestionId(
            Long handoverId,
            Long memberId,
            UUID clientQuestionId
    );

    /* 본인 대화의 최근 질문과 답 (최신순) */
    List<BetabotMessage> findTop6ByHandoverIdAndMemberIdAndDocumentIdAndResultOrderByAskedAtDescIdDesc(
            Long handoverId,
            Long memberId,
            Long documentId,
            String result
    );

    /* 본인 대화 전체 (오래된 순). 근거도 한 번에 읽는다 */
    @EntityGraph(attributePaths = "evidences")
    List<BetabotMessage> findByHandoverIdAndMemberIdAndResultNotOrderByAskedAtAscIdAsc(
            Long handoverId,
            Long memberId,
            String result
    );

    /* 최신 승인본. 없으면 null */
    @Query(value = """
            select id from handover_documents
             where company_id = :companyId and handover_id = :handoverId
             order by version_no desc limit 1
            """, nativeQuery = true)
    Long findLatestDocumentId(@Param("companyId") Long companyId, @Param("handoverId") Long handoverId);

    /* 이 답에서 보낸 문의. 없으면 null */
    @Query(value = "select id from inquiries where message_id = :messageId", nativeQuery = true)
    Long findInquiryId(@Param("messageId") Long messageId);

    interface InquiryRow {
        Long getMessageId();
        Long getInquiryId();
    }

    /* 이 건의 답에서 보낸 문의 */
    @Query(value = """
            select message_id as "messageId", id as "inquiryId" from inquiries
             where handover_id = :handoverId
            """, nativeQuery = true)
    List<InquiryRow> findInquiries(@Param("handoverId") Long handoverId);
}
