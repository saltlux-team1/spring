package com.nagalge.domain.handover.service;

import java.time.OffsetDateTime;

// 다른 컨텍스트는 회사·건 ID로 건에 딸린 자료를 삭제한다. 건을 닫는 트랜잭션 안에서 불리며,
// 실패하면 닫기가 되돌려지고 다음 만료 확인 때 다시 시도된다.
public interface CaseCleanup {
    record Closed(
            String companyId,
            String handoverId,
            String closeReason,
            OffsetDateTime openedAt,
            OffsetDateTime firstApprovedAt,
            OffsetDateTime closedAt) {}

    void clean(Closed event);
}
