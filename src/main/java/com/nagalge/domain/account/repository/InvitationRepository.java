package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.Invitation;
import com.nagalge.domain.account.entity.Member;
import org.springframework.data.jpa.repository.*;
import java.util.List;

public interface InvitationRepository extends JpaRepository<Invitation, Long> {
    Invitation findByDigest(String digest);

    // 종료된 건의 초대는 삭제 작업이 지울 때까지 남아 있어도 보여 주지 않는다
    @Query(value = """
            select i.* from invitations i
            where i.invited_by = :senderId
              and not exists (select 1 from handovers h where h.id = i.handover_id and h.status = 'closed')
            order by i.id
            """, nativeQuery = true)
    List<Invitation> findOpenBySender(long senderId);

    List<Invitation> findByCaseId(String caseId);
}
