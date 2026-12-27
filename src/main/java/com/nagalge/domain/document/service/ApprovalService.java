package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.document.dto.ApprovalDto.Approved;
import com.nagalge.domain.document.entity.ApprovalRequest;
import com.nagalge.domain.document.repository.ApprovalRequestRepository;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.UUID;

import static com.nagalge.global.exception.ErrorCode.*;

// API-036 승인 (SUBM-003, DOC-001). 지식 그래프 반영(KG-003)은 아직 연결하지 않았다
@Service
@Transactional
@RequiredArgsConstructor
public class ApprovalService {

    private static final String REQUESTED = "requested";
    private static final String APPROVED = "approved";
    private static final int FIRST_VERSION = 1;
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final Sessions sessions;
    private final HandoverRepository handovers;
    private final HandoverService handoverService;
    private final ApprovalRequestRepository approvalRequests;

    public Approved approve(String token, String handoverId, String requestId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);

        long id = Sessions.parseId(handoverId);
        long approvalId = Sessions.parseId(requestId);

        // 철회·종료와 겹치면 먼저 저장된 쪽을 따른다. 건을 회원보다 먼저 잠근다
        handovers.lockHandover(id);

        Member member = sessions.current(token);
        Handover handover = findOwned(handoverId, member);

        return sessions.once(
                member,
                "approve/" + handoverId + "/" + requestId,
                key,
                null,
                Approved.class,
                () -> approve(member, handover, approvalId));
    }

    private Approved approve(Member member, Handover handover, long approvalId) {
        ApprovalRequest request = approvalRequests
                .findByIdAndHandoverId(approvalId, Long.valueOf(handover.id()))
                .orElseThrow(() -> new BusinessException(NOT_FOUND));

        if (APPROVED.equals(request.getStatus())) return result(handover, "already_done");
        if (!REQUESTED.equals(request.getStatus())) throw new BusinessException(ALREADY_CHANGED);

        Long memberId = Long.valueOf(member.id());

        // 직접 작성으로 전환한 건만 자기가 쓴 글을 승인할 수 있다
        if (!handover.direct() && memberId.equals(request.getRequestedBy()))
            throw new BusinessException(SELF_APPROVAL_FORBIDDEN);

        // 건 상태, 최초 승인일, 기한, 감사 기록, 공개 알림
        handoverService.review(member, handover.id(), APPROVED);

        request.approve(memberId, handover.approved);
        approvalRequests.createFirstDocument(request.getId(), handover.approved);

        return result(handover, null);
    }

    // 건이 없거나 볼 수 없으면 404, 볼 수 있지만 C가 아니면 403
    private Handover findOwned(String handoverId, Member member) {
        Handover handover = handovers.find(handoverId);

        if (handover == null || !handover.active(sessions.now()) || handover.role(member) == null)
            throw new BusinessException(NOT_FOUND);

        if (!handover.owner().equals(member)) throw new BusinessException(FORBIDDEN);

        return handover;
    }

    private Approved result(Handover handover, String notice) {

        return new Approved(
                handover.id(),
                handover.status,
                FIRST_VERSION,
                handover.approved.withOffsetSameInstant(KST),
                handover.direct(),
                notice);
    }
}
