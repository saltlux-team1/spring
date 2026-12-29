package com.nagalge.domain.notification.repository;

import com.nagalge.domain.notification.entity.Notification;
import org.springframework.data.jpa.repository.*;
import java.time.OffsetDateTime;
import java.util.List;

public interface NotificationRepository extends JpaRepository<Notification, Long> {
    @Modifying
    @Query(value = """
            insert into notifications (company_id, dedupe_key, member_id, email, kind, handover_id, invitation_id,
                                       send_at, close_due_at, mail_status, next_mail_at, mail_attempts)
            values (cast(:companyId as bigint), :key, cast(:memberId as bigint), :email, :kind,
                    cast(:caseId as bigint), cast(:invitationId as bigint), :at, :due, 'scheduled', :at, 0)
            on conflict (dedupe_key) do nothing
            """, nativeQuery = true)
    void enqueue(String companyId, String key, String memberId, String email, String kind, String caseId,
                 String invitationId, OffsetDateTime at, OffsetDateTime due);

    List<Notification> findByMemberIdAndSendAtLessThanEqualOrderBySendAtDesc(String memberId, OffsetDateTime now);

    @Modifying
    @Query("""
            delete from Notification n where n.caseId = :id
            and (:only = false or (n.kind = 'deletion_notice' and n.sendAt > :now))
            """)
    void cancel(String id, boolean only, OffsetDateTime now);

    void deleteByInvitationId(String invitationId);
    void deleteByKindAndSendAtLessThanEqual(String kind, OffsetDateTime time);

    @Query(value = """
            select * from notifications where mail_status = 'scheduled' and next_mail_at <= :now
            order by next_mail_at limit 50 for update skip locked
            """, nativeQuery = true)
    List<Notification> claim(OffsetDateTime now);
}
