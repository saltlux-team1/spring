package com.nagalge.domain.document.repository;

import com.nagalge.domain.document.entity.ApprovalRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, Long> {

    // 가장 최근 반려 1건 (status = "rejected", 요청 번호가 가장 큰 것)
    Optional<ApprovalRequest> findFirstByHandoverIdAndStatusOrderByRequestNoDesc(Long handoverId, String status);
}