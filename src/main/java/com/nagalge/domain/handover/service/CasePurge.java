package com.nagalge.domain.handover.service;

import com.nagalge.domain.account.service.InvitationService;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.*;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

// 종료가 확정된 건의 데이터를 지운다. 종료 작업(JOB-09)이 부르며, 이미 지운 건이면 아무것도 하지 않는다
@Service
@Transactional
@RequiredArgsConstructor
public class CasePurge {
    private final HandoverRepository cases;
    private final HandoverMetricRepository metrics;
    private final InvitationService invitations;
    private final List<CaseCleanup> cleaners;

    public void purge(String companyId, String handoverId, String closeReason) {
        cases.lockHandover(Long.parseLong(handoverId));
        Handover h = cases.find(handoverId);
        if (h == null) return;
        if (!h.closed() || !h.company.id().equals(companyId))
            throw new IllegalStateException("종료되지 않았거나 회사가 다른 건은 지울 수 없음");
        var closedAt = metrics.findByHandoverId(handoverId).closedAt();
        for (var cleaner : cleaners)
            cleaner.clean(new CaseCleanup.Closed(
                    companyId, handoverId, closeReason, h.opened, h.approved, closedAt));
        // 접근 권한이 수락한 초대를 가리키므로 권한 행을 먼저 지운 뒤 초대와 건을 지운다
        h.access.clear();
        h.forgetInvitations();
        cases.flush();
        invitations.remove(handoverId);
        cases.delete(h);
    }
}
