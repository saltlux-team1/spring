package com.nagalge.domain.handover.service;

import java.time.OffsetDateTime;

// 다른 컨텍스트는 회사·건 ID로 건에 딸린 자료를 삭제한다. 건 행을 지우는 트랜잭션 안에서 불리며(CasePurge),
// 실패하면 삭제가 되돌려지고 종료 작업(JOB-09)이 다시 시도한다. 접근은 그 전에 이미 끝나 있다.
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
