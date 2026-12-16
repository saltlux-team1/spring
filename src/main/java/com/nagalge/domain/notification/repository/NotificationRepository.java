package com.nagalge.domain.notification.repository;

import com.nagalge.domain.notification.entity.Notification;
import org.springframework.data.jpa.repository.*;
import java.time.OffsetDateTime;
import java.util.List;

public interface NotificationRepository extends JpaRepository<Notification, Long> {
    @Modifying
    @Query(value = """
            insert into notifications (event_key, member_id, case_id, kind, send_at, due, reason,
                                       next_attempt, recipient, content, delivery_id, attempts, version)
            values (:key, cast(:memberId as bigint), cast(:caseId as bigint), :kind, :at, :due, :reason, :at, :email, :content, :deliveryId, 0, 0)
            on conflict (event_key) do nothing
            """, nativeQuery = true)
    void enqueue(String key, String memberId, String caseId, String kind, OffsetDateTime at,
                 OffsetDateTime due, String reason, String email, String content, String deliveryId);

    List<Notification> findByMemberIdAndSendAtLessThanEqualOrderBySendAtDesc(String memberId, OffsetDateTime now);

    @Modifying
    @Query("delete from Notification n where n.caseId = :id and (:only = false or (n.kind = 'deletion_notice' and n.sendAt > :now))")
    void cancel(String id, boolean only, OffsetDateTime now);

    void deleteByKeyStartingWith(String prefix);
    void deleteByKindAndSendAtLessThanEqual(String kind, OffsetDateTime time);

    @Query(value = """
            select * from notifications where delivery_id is not null and next_attempt <= :now
            order by next_attempt limit 50 for update skip locked
            """, nativeQuery = true)
    List<Notification> claim(OffsetDateTime now);
}
