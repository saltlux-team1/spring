package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.Member.Company;
import org.springframework.data.jpa.repository.*;
import jakarta.persistence.LockModeType;

public interface CompanyRepository extends JpaRepository<Company, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Company c where c.id = :id")
    Company lockById(Long id);
}
