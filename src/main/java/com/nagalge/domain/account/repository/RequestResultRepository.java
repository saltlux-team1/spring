package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.RequestResult;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.OffsetDateTime;

public interface RequestResultRepository extends JpaRepository<RequestResult, String> {
    void deleteByOperation(String operation);
    void deleteByCaseId(String caseId);
    void deleteByExpiresAtLessThanEqual(OffsetDateTime now);
}
