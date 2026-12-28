package com.nagalge.domain.document.repository;

import com.nagalge.domain.document.entity.ApprovalRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, Long> {

    // 가장 최근 반려 1건 (status = "rejected", 요청 번호가 가장 큰 것)
    Optional<ApprovalRequest> findFirstByHandoverIdAndStatusOrderByRequestNoDesc(Long handoverId, String status);

    // 이 건의 승인 요청 1건
    Optional<ApprovalRequest> findByIdAndHandoverId(Long id, Long handoverId);

    // 승인 요청본 내용 (JSON)
    @Query(value = "select cast(content as text) from approval_requests where id = :requestId", nativeQuery = true)
    String findContent(@Param("requestId") Long requestId);

    // 승인 요청본 내용을 그대로 옮겨 승인본 v1을 만든다. 베타봇은 graph_revision의 그래프만 읽는다
    @Modifying
    @Query(value = """
            insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content,
                graph_revision, created_at)
            select company_id, handover_id, 1, id, content, :graphRevision, :now
              from approval_requests
             where id = :requestId
            """, nativeQuery = true)
    void createFirstDocument(
            @Param("requestId") Long requestId,
            @Param("graphRevision") UUID graphRevision,
            @Param("now") OffsetDateTime now);
}