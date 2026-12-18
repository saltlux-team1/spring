package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.RequestReplay;
import org.springframework.data.jpa.repository.*;
import java.time.OffsetDateTime;
import java.util.UUID;

public interface RequestReplayRepository extends JpaRepository<RequestReplay, Long> {
    RequestReplay findByMemberIdAndApiAndRequestKey(String memberId, String api, UUID requestKey);

    void deleteByApi(String api);

    @Modifying
    @Query(value = "delete from request_replays where response_ref ->> 'handoverId' = :handoverId", nativeQuery = true)
    void deleteByHandoverId(String handoverId);

    void deleteByExpiresAtLessThanEqual(OffsetDateTime now);
}
