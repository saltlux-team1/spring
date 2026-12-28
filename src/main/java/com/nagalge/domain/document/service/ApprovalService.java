package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.document.dto.ApprovalDto.Approved;
import com.nagalge.domain.document.entity.ApprovalRequest;
import com.nagalge.domain.document.repository.ApprovalRequestRepository;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.ZoneOffset;
import java.util.UUID;

import static com.nagalge.global.exception.ErrorCode.*;

/**
 * API-036 승인 (SUBM-003, DOC-001, KG-003).
 * [확인] - [그래프 저장] - [다시 확인하고 승인 저장, 그래프 공개]로 나누고, 확인과 저장만 각각 트랜잭션으로 묶는다.
 * 그래프를 저장하는 동안 건을 잠그지 않으므로, 그 사이 철회·반려·종료가 저장되면 승인하지 않는다.
 */
@Service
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
    private final ApprovalGraphService approvalGraph;
    private final TransactionTemplate transactions;

    // 그래프에 넣을 내용. 이미 결정된 요청이면 content가 null
    private record Ready(Scope scope, String content) {}

    public Approved approve(String token, String handoverId, String requestId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);

        Sessions.parseId(handoverId);
        long approvalId = Sessions.parseId(requestId);

        // 첫 번째 트랜잭션: 권한과 상태 확인, 요청본 내용 읽기
        Ready ready = transactions.execute(status -> check(token, handoverId, approvalId));

        // 새로 승인할 것이 없으면 그래프를 만들지 않고 결과만 돌려준다
        if (ready.content() == null)
            return transactions.execute(status -> saveOnce(token, handoverId, requestId, key, ready.scope(), null));

        // 그래프와 승인본을 이어 주는 번호. 시도할 때마다 새로 만들어 다른 요청의 그래프와 섞이지 않는다
        UUID revision = UUID.randomUUID();
        try {
            // 잠금 없이 그래프를 비공개로 저장
            approvalGraph.prepare(ready.scope(), revision, ready.content());

            // 두 번째 트랜잭션: 건을 잠그고 다시 확인한 뒤, 승인을 저장하고 그래프 공개
            return transactions.execute(status -> saveOnce(token, handoverId, requestId, key, ready.scope(), revision));
        } finally {
            // 공개 안 된 그래프 삭제. 성공하면 지울게 없음
            approvalGraph.discardUnpublished(ready.scope(), revision);
        }
    }

    // 승인할 수 있는 요청인지 확인하고 그래프에 넣을 내용을 읽는다. 저장은 하지 않는다
    private Ready check(String token, String handoverId, long approvalId) {
        Member member = sessions.current(token);
        Handover handover = findOwned(handoverId, member);
        ApprovalRequest request = findRequest(handover, approvalId);
        Scope scope = new Scope(handover.company.id(), handover.id());

        if (!REQUESTED.equals(request.getStatus())) return new Ready(scope, null);

        checkSelfApproval(member, handover, request);

        return new Ready(scope, approvalRequests.findContent(approvalId));
    }

    // 건을 잠그고 승인을 저장한다. 같은 요청 키로 다시 오면 저장해 둔 처음 응답을 준다
    private Approved saveOnce(String token, String handoverId, String requestId, UUID key, Scope scope, UUID revision) {
        // 그래프를 저장하는 동안 들어온 철회는 이미 저장돼 있어 아래 상태 확인에서 걸린다.
        // 여기부터 커밋까지는 건을 잠가 철회·종료가 끼어들지 못하게 한다. 건을 회원보다 먼저 잠근다
        handovers.lockHandover(Sessions.parseId(handoverId));

        Member member = sessions.current(token);
        Handover handover = findOwned(handoverId, member);

        return sessions.once(
                member,
                "approve/" + handoverId + "/" + requestId,
                key,
                null,
                Approved.class,
                () -> saveApproval(member, handover, Sessions.parseId(requestId), scope, revision));
    }

    // 실제 승인 처리. 여기서 실패하면 승인, 감사 기록, 승인본이 모두 취소된다
    private Approved saveApproval(Member member, Handover handover, long approvalId, Scope scope, UUID revision) {
        ApprovalRequest request = findRequest(handover, approvalId);

        // 그래프를 저장하는 동안 상태가 바뀌었을 수 있어 다시 확인한다
        if (APPROVED.equals(request.getStatus())) return result(handover, "already_done");
        if (!REQUESTED.equals(request.getStatus())) throw new BusinessException(ALREADY_CHANGED);

        checkSelfApproval(member, handover, request);

        // 건 상태, 최초 승인일, 기한, 감사 기록, 공개 알림
        handoverService.review(member, handover.id(), APPROVED);

        // 요청을 승인으로 바꾸고, 요청본 내용으로 승인본 v1을 만든다
        request.approve(Long.valueOf(member.id()), handover.approved);
        approvalRequests.createFirstDocument(request.getId(), revision, handover.approved);

        // 공개에 실패하면 승인도 저장하지 않도록 커밋 직전에 공개한다
        approvalGraph.publish(scope, revision);

        return result(handover, null);
    }

    private ApprovalRequest findRequest(Handover handover, long approvalId) {

        return approvalRequests
                .findByIdAndHandoverId(approvalId, Long.valueOf(handover.id()))
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
    }

    // 직접 작성으로 전환한 건만 자기가 쓴 글을 승인할 수 있다
    private static void checkSelfApproval(Member member, Handover handover, ApprovalRequest request) {
        if (!handover.direct() && Long.valueOf(member.id()).equals(request.getRequestedBy()))
            throw new BusinessException(SELF_APPROVAL_FORBIDDEN);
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
