package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.document.dto.WorkDocumentDto.*;
import com.nagalge.domain.document.entity.WorkItem;
import com.nagalge.domain.document.repository.ApprovalRequestRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository.QuestionRow;
import com.nagalge.domain.document.repository.WorkItemRepository;
import com.nagalge.domain.document.repository.WorkItemRepository.SourceRow;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static com.nagalge.global.exception.ErrorCode.*;
import static java.util.stream.Collectors.*;

// API-029 작업본 보기 (WORK-001)
@Service
@Transactional   // readOnly 불가: sessions.current()가 회원 행을 FOR UPDATE로 읽음
@RequiredArgsConstructor
public class WorkDocumentService {

    private static final String SUPERVISOR = "supervisor";  // C
    private static final Set<String> WRITER_ROLES = Set.of("predecessor", "current_predecessor");   // A나 A′
    private static final String APPROVAL_PENDING = "approval_pending";  // 건상태: 승인요청중
    private static final String APPROVED = "approved";                  // 건상태: 승인됨
    private static final String REJECTED = "rejected";                  // 건상태: 반려본
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);        // Sessions.now()와 같은 기준

    private final Sessions sessions;
    private final HandoverRepository handovers;
    private final WorkItemRepository workItems;
    private final ApprovalRequestRepository approvalRequests;
    private final WorkDocumentQueryRepository queries;

    public WorkDocument get(String token, String handoverId) {
        Member m = sessions.current(token);          // 로그인 안 함 -> 401
        Handover h = handovers.find(handoverId);     // ID 형식이 틀림 -> 404
        checkAccess(h, m);

        long id = Long.parseLong(h.id());
        List<QuestionRow> questions = queries.findQuestions(id);
        List<WorkItem> items = workItems.findByHandoverId(id);

        String draftStatus = toDraftStatus(queries.findLatestDraftStatus(id));
        boolean locked = APPROVAL_PENDING.equals(h.status);
        Rejection lastRejection = approvalRequests
                .findFirstByHandoverIdAndStatusOrderByRequestNoDesc(id, REJECTED)
                .map(r -> new Rejection(r.getRejectReason(), r.getDecidedAt()))
                .orElse(null);

        // 초안 전: 항목 없음, 빈 필수 항목 수 = 필수 문항 전체 수
        if (items.isEmpty()) {
            int requiredCount = (int) questions.stream().filter(QuestionRow::getRequired).count();
            return new WorkDocument(draftStatus, locked, requiredCount, lastRejection, List.of());
        }

        Map<Long, WorkItem> itemByQuestion = items.stream()
                .collect(toMap(WorkItem::getQuestionId, w -> w));
        Map<Long, List<Source>> sourcesByItem = workItems.findSources(id).stream()
                .collect(groupingBy(SourceRow::getWorkItemId,
                        mapping(r -> new Source(r.getFileName(), r.getLocation(), toKst(r.getFileDatedAt())),
                                toList())));

        // 문항 순서(섹션 순서 -> 문항 순서)대로 섹션별로 묶기
        Map<Integer, String> sectionNames = new LinkedHashMap<>();
        Map<Integer, List<Item>> sectionItems = new LinkedHashMap<>();
        int emptyRequired = 0;

        // 문항 순서대로 돌면서 항목을 만들고 세션별로 담음 그리고 빈필수항목 셈
        for (QuestionRow q : questions) {
            WorkItem w = itemByQuestion.get(q.getQuestionId());
            boolean blank = (w == null) || w.getContent().isBlank();
            if (q.getRequired() && blank) emptyRequired++;
            if (w == null) continue;

            Item item = new Item(
                    String.valueOf(w.getId()),
                    String.valueOf(q.getQuestionId()),
                    q.getQuestionText(),
                    q.getRequired(),
                    w.getContent(),
                    w.getSourceType(),
                    sourcesByItem.getOrDefault(w.getId(), List.of()),
                    w.getMaterialValue(),
                    w.getLockVersion(),
                    w.getUpdatedAt());

            sectionNames.putIfAbsent(q.getSectionOrder(), q.getSectionName());
            sectionItems.computeIfAbsent(q.getSectionOrder(), k -> new ArrayList<>()).add(item);
        }

        List<Section> sections = sectionItems.entrySet().stream()
                .map(e -> new Section(sectionNames.get(e.getKey()), e.getValue()))
                .toList();

        return new WorkDocument(draftStatus, locked, emptyRequired, lastRejection, sections);
    }

    // 권한 판단 순서: 404 -> 409 ->  403
    private void checkAccess(Handover h, Member m) {
        if (h == null || !h.active(sessions.now())) throw new BusinessException(NOT_FOUND);  // 없음, 종료

        String role = h.role(m);                                   // 다른 회사, 퇴사, 역할 없음 ->  null
        if (role == null) throw new BusinessException(NOT_FOUND);

        boolean writer = isWriter(h, role);
        boolean supervisor = SUPERVISOR.equals(role);
        if (!writer && !supervisor) throw new BusinessException(NOT_FOUND);   // B, 전환 뒤 A/A′

        if (APPROVED.equals(h.status)) throw new BusinessException(DRAFT_VIEW_CLOSED);

        if (writer) return;                                        // 작성자 -> 200
        if (!APPROVAL_PENDING.equals(h.status)) throw new BusinessException(FORBIDDEN); // 작성 중인 전환 전 C
        // 검토 중인 전환 전 C -> 200 (읽기 전용)
    }

    // 작성자: 전환 전에는 A 또는 A′, 전환 뒤에는 C
    private boolean isWriter(Handover h, String role) {
        return h.direct() ? SUPERVISOR.equals(role) : WRITER_ROLES.contains(role);
    }

    // jobs.status -> draftStatus (철자는 와이어프레임 나오면 확정)
    private String toDraftStatus(Optional<String> jobStatus) {
        return jobStatus.map(s -> switch (s) {
            case "succeeded" -> "ready";
            case "failed" -> "failed";
            default -> "generating";          // waiting, running
        }).orElse("not_started");             // 초안 작업이 아직 없음
    }

    // native 쿼리의 timestamptz는 Instant로 옴 -> 응답용 OffsetDateTime
    private OffsetDateTime toKst(Instant time) {
        return time == null ? null : time.atOffset(KST);
    }
}