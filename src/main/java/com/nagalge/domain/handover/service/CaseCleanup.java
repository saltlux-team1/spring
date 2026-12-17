package com.nagalge.domain.handover.service;

import java.time.OffsetDateTime;

// 다른 컨텍스트는 회사·건 ID로 지표를 먼저 저장하고 삭제를 멱등하게 처리한다.
public interface CaseCleanup {
    @jakarta.persistence.Embeddable
    record Closed(
            String companyId,
            String handoverId,
            String closeReason,
            OffsetDateTime openedAt,
            OffsetDateTime firstApprovedAt,
            OffsetDateTime closedAt) {}

    void clean(Closed event);
}
