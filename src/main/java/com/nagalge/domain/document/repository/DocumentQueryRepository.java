package com.nagalge.domain.document.repository;

import com.nagalge.domain.document.entity.ApprovalRequest;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** 승인본(handover_documents)을 읽는다. 저장은 하지 않는다 */
public interface DocumentQueryRepository extends Repository<ApprovalRequest, Long> {

    // 승인본 한 버전
    interface DocumentRow {
        Integer getVersionNo();
        String getContent();        // ApprovalContent 모양의 JSON
    }

    // 버전과 내용을 한 번에 읽어, 그 사이 새 버전이 나와도 서로 어긋나지 않는다
    @Query(value = """
            select version_no as "versionNo", cast(content as text) as "content"
              from handover_documents
             where company_id = :companyId and handover_id = :handoverId
             order by version_no desc
             limit 1
            """, nativeQuery = true)
    Optional<DocumentRow> findLatest(
            @Param("companyId") long companyId,
            @Param("handoverId") long handoverId);
}
