package com.nagalge.domain.handover.service;

import com.nagalge.domain.account.service.InvitationService;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.*;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;

/** 종료가 확정된 건의 데이터를 지운다. 종료 작업(JOB-09)이 부르며, 이미 지운 건이면 아무것도 하지 않는다 */
@Service
@Transactional
@RequiredArgsConstructor
public class CasePurge {
    private final HandoverRepository handoverRepository;
    private final HandoverMetricRepository handoverMetricRepository;
    private final InvitationService invitationService;
    private final List<CaseCleanup> caseCleanups;

    public void purge(String companyId, String handoverId, String closeReason) {
        handoverRepository.lockHandover(Long.parseLong(handoverId));
        Handover handover = handoverRepository.find(handoverId);
        if (handover == null) return;
        if (!handover.isClosed() || !handover.company.id().equals(companyId)) {
            throw new IllegalStateException("종료되지 않았거나 회사가 다른 건은 지울 수 없음");
        }

        cleanRelatedData(handover, companyId, closeReason);
        deleteHandover(handover);
    }

    private void cleanRelatedData(Handover handover, String companyId, String closeReason) {
        String handoverId = handover.id();
        OffsetDateTime closedAt = handoverMetricRepository.findByHandoverId(handoverId).orElseThrow().getClosedAt();
        var event = new CaseCleanup.Closed(
                companyId, handoverId, closeReason, handover.opened, handover.approved, closedAt);

        for (CaseCleanup caseCleanup : caseCleanups) {
            caseCleanup.clean(event);
        }
    }

    // 접근 권한이 수락한 초대를 가리키므로 권한 행을 먼저 지운 뒤 초대와 건을 지운다.
    // JPA로 건을 지우면 문항부터 지워 작업본·보완 질문·베타봇 근거의 외래 키에 걸린다. 건 행만 지우고 나머지는 DB에 맡긴다
    private void deleteHandover(Handover handover) {
        handover.access.clear();
        handover.forgetInvitations();
        handoverRepository.flush();
        invitationService.remove(handover.id());
        handoverRepository.deleteWithRelatedRows(Long.parseLong(handover.id()));
    }
}
