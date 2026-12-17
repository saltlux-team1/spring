package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.Member;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;

public interface AccountRepository extends JpaRepository<Member, Long> {
    Member findByEmail(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.id = :id")
    Member lockById(Long id);
}
