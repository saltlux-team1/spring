package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.latestitem.dto.LatestItemDto;
import com.nagalge.domain.latestitem.repository.LatestItemRepository;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.CandidateDetail;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.LatestItem;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.nagalge.global.exception.ErrorCode.*;

/** 최신본 확정 (API-027, LATEST-002) */
@Service
@RequiredArgsConstructor
public class LatestItemService {
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);
    private static final String SUPERVISOR = "supervisor";
    private static final String PREDECESSOR = "predecessor";
    private static final String ACTIVE_PREDECESSOR = "active_predecessor";
    // 건의 상태와 자료 처리 상태 (handovers.status, material_status)
    private static final String DRAFTING = "drafting";
    private static final String MATERIAL_STATUS_COMPLETED = "completed";
    private static final String MATERIAL_STATUS_FAILED = "failed";

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final LatestItemRepository latestItemRepository;
    private final LatestPickJobRepository latestPickJobRepository;

    /** API-027 최신본 확정 목록 */
    // 처리 상태와 목록을 같은 DB 스냅샷에서 읽는다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LatestItemDto.LatestItemList list(String token, String handoverId) {
        Member member = sessions.currentForRead(token);
        long id = Sessions.parseId(handoverId);
        Handover handover = findWritable(id, member);
        long companyId = Long.parseLong(handover.company.id());
        checkMaterialCompleted(handover);
        checkPicked(companyId, id);

        Map<Long, List<CandidateDetail>> candidatesByItem = latestItemRepository.findCandidateDetails(companyId, id)
                .stream()
                .collect(Collectors.groupingBy(CandidateDetail::itemId));
        List<LatestItemDto.LatestItem> items = latestItemRepository.findItems(companyId, id).stream()
                .map(item -> toItem(item, candidatesByItem.getOrDefault(item.id(), List.of())))
                .toList();

        return new LatestItemDto.LatestItemList(items);
    }

    // ---- 권한과 상태 ----

    // 작성 중인 건을 지금 쓰는 사람만: 직접 작성 전환 전에는 A·A', 전환 뒤에는 C.
    // 없는 건, 종료된 건, 권한이 끝난 사람에게는 건을 숨긴다
    private Handover findWritable(long handoverId, Member member) {
        Handover handover = handoverRepository.findById(handoverId)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
        String role = handover.role(member);
        if (!handover.active(sessions.now()) || role == null) throw new BusinessException(NOT_FOUND);

        boolean writable = handover.direct()
                ? role.equals(SUPERVISOR)
                : role.equals(PREDECESSOR) || role.equals(ACTIVE_PREDECESSOR);
        if (!writable || !handover.status.equals(DRAFTING)) throw new BusinessException(FORBIDDEN);

        return handover;
    }

    private static void checkMaterialCompleted(Handover handover) {
        if (handover.materialStatus.equals(MATERIAL_STATUS_FAILED)) throw new BusinessException(MATERIAL_FAILED);
        if (!handover.materialStatus.equals(MATERIAL_STATUS_COMPLETED)) {
            throw new BusinessException(MATERIAL_PROCESSING);
        }
    }

    // 자료 처리가 끝난 뒤 최신본 고르기(JOB-04)가 따로 돈다. 성공하기 전에 목록을 주면
    // 비어 있거나 지난번 결과라서, 값이 다른 항목이 없는 것으로 잘못 보인다
    private void checkPicked(long companyId, long handoverId) {
        String status = latestPickJobRepository.findLatestStatus(companyId, handoverId).orElse(null);
        if (LatestPickJobRepository.FAILED.equals(status)) throw new BusinessException(MATERIAL_FAILED);
        if (!LatestPickJobRepository.SUCCEEDED.equals(status)) throw new BusinessException(MATERIAL_PROCESSING);
    }

    // ---- 응답 변환 ----

    private static LatestItemDto.LatestItem toItem(LatestItem item, List<CandidateDetail> candidates) {
        return new LatestItemDto.LatestItem(
                Long.toString(item.id()),
                item.label(),
                item.subject(),
                item.status(),
                candidates.stream().map(LatestItemService::toCandidate).toList()
        );
    }

    private static LatestItemDto.LatestCandidate toCandidate(CandidateDetail candidate) {
        return new LatestItemDto.LatestCandidate(
                Long.toString(candidate.id()),
                candidate.value(),
                candidate.decidedOn(),
                new LatestItemDto.CandidateSource(
                        candidate.fileName(),
                        candidate.location(),
                        toKst(candidate.fileDatedAt())
                ),
                candidate.proposed(),
                candidate.confirmed()
        );
    }

    private static OffsetDateTime toKst(OffsetDateTime time) {
        return time == null ? null : time.withOffsetSameInstant(KST);
    }
}
