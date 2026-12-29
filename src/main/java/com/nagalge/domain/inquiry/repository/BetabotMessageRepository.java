package com.nagalge.domain.inquiry.repository;

import com.nagalge.domain.inquiry.entity.BetabotMessage;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BetabotMessageRepository extends JpaRepository<BetabotMessage, Long> {

    /** 화면이 만든 질문 ID 로 찾는다. 같은 질문을 다시 보냈는지 볼 때 쓴다 */
    @Query("""
            select message from BetabotMessage message
             where message.handoverId = :handoverId
               and message.memberId = :memberId
               and message.clientQuestionId = :clientQuestionId
            """)
    Optional<BetabotMessage> findByClientQuestion(
            @Param("handoverId") Long handoverId,
            @Param("memberId") Long memberId,
            @Param("clientQuestionId") UUID clientQuestionId
    );

    /** 본인 대화에서 이 승인본으로 답한 최근 질문과 답 (최신순) */
    @Query("""
            select message from BetabotMessage message
             where message.handoverId = :handoverId
               and message.memberId = :memberId
               and message.documentId = :documentId
               and message.result = :result
             order by message.askedAt desc, message.id desc
            """)
    List<BetabotMessage> findRecent(
            @Param("handoverId") Long handoverId,
            @Param("memberId") Long memberId,
            @Param("documentId") Long documentId,
            @Param("result") String result,
            Limit limit
    );

    /** 본인 대화 전체 (오래된 순). 근거도 한 번에 읽는다 */
    @EntityGraph(attributePaths = "evidences")
    @Query("""
            select message from BetabotMessage message
             where message.handoverId = :handoverId
               and message.memberId = :memberId
               and message.result <> :excludedResult
             order by message.askedAt, message.id
            """)
    List<BetabotMessage> findConversation(
            @Param("handoverId") Long handoverId,
            @Param("memberId") Long memberId,
            @Param("excludedResult") String excludedResult
    );

    /** 최신 승인본 */
    @Query(value = """
            select id from handover_documents
             where company_id = :companyId and handover_id = :handoverId
             order by version_no desc limit 1
            """, nativeQuery = true)
    Optional<Long> findLatestDocumentId(
            @Param("companyId") Long companyId,
            @Param("handoverId") Long handoverId
    );

    /** 이 답에서 보낸 문의 */
    @Query(value = "select id from inquiries where message_id = :messageId", nativeQuery = true)
    Optional<Long> findInquiryId(@Param("messageId") Long messageId);

    /** 답과 그 답에서 보낸 문의의 짝 */
    interface InquiryRow {
        Long getMessageId();
        Long getInquiryId();
    }

    /** 이 건의 답에서 보낸 문의 */
    @Query(value = """
            select message_id as "messageId", id as "inquiryId" from inquiries
             where handover_id = :handoverId
            """, nativeQuery = true)
    List<InquiryRow> findInquiries(@Param("handoverId") Long handoverId);
}
