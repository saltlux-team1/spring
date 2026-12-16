package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.Invitation;
import com.nagalge.domain.account.entity.Member;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface InvitationRepository extends JpaRepository<Invitation, Long> {
    Invitation findByDigest(String digest);
    List<Invitation> findBySenderOrderById(Member sender);
    List<Invitation> findByCaseId(String caseId);
}
