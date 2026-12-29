package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.document.dto.WorkDocumentDto.Item;
import com.nagalge.domain.document.dto.WorkDocumentDto.Rejection;
import com.nagalge.domain.document.dto.WorkDocumentDto.Section;
import com.nagalge.domain.document.dto.WorkDocumentDto.Source;
import com.nagalge.domain.document.dto.WorkDocumentDto.UpdateItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.UpdatedItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.WorkDocument;
import com.nagalge.domain.document.entity.WorkItem;
import com.nagalge.domain.document.repository.ApprovalRequestRepository;
import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository.QuestionRow;
import com.nagalge.domain.document.repository.WorkItemRepository;
import com.nagalge.domain.document.repository.WorkItemRepository.SourceRow;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.repository.WorkEditGraphJobRepository;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.nagalge.global.exception.ErrorCode.*;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

/** API-029 작업본 보기 (WORK-001), API-030 작업본 항목 고치기 (WORK-002) */
@Service
@Transactional   // sessions.current()가 회원 행을 잠그므로 readOnly로 두지 않는다
@RequiredArgsConstructor
public class WorkDocumentService {

    private static final String SUPERVISOR = "supervisor";
    private static final Set<String> WRITER_ROLES = Set.of("predecessor", "active_predecessor");
    private static final String DRAFTING = "drafting";
    private static final String PENDING = "approval_pending";
    private static final String APPROVED = "approved";
    private static final String REJECTED = "rejected";
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final WorkItemRepository workItemRepository;
    private final ApprovalRequestRepository approvalRequestRepository;
    private final WorkDocumentQueryRepository workDocumentQueryRepository;
    private final FollowupItemRepository followupItemRepository;
    private final AuditService auditService;
    private final WorkEditGraphJobRepository workEditGraphJobRepository;

    /** API-029 작업본 보기 */
    public WorkDocument get(String token, String handoverId) {
        Member member = sessions.current(token);
        Handover handover = handoverRepository.find(handoverId);
        checkViewable(handover, member);

        long id = Long.parseLong(handover.id());
        List<QuestionRow> questions = workDocumentQueryRepository.findQuestions(id);
        Map<Long, WorkItem> itemByQuestion = workItemRepository.findByHandoverId(id).stream()
                .collect(toMap(WorkItem::getQuestionId, workItem -> workItem));

        return new WorkDocument(
                findDraftStatus(id),
                PENDING.equals(handover.status),
                countEmptyRequired(questions, itemByQuestion),
                findLastRejection(id),
                findSections(id, questions, itemByQuestion));
    }

    /** API-030 작업본 항목 고치기 */
    public UpdatedItem update(String token, String handoverId, String workItemId, UpdateItem request) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long id = Sessions.parseId(handoverId);
        long itemId = Sessions.parseId(workItemId);

        // 승인 요청·직접 작성 전환·보완 질문 저장과 겹치면 먼저 저장된 쪽을 따른다. 건을 회원보다 먼저 잠근다
        handoverRepository.lockHandover(id);
        Member member = sessions.current(token);
        Handover handover = handoverRepository.find(handoverId);
        checkEditable(handover, member);

        WorkItem workItem = findWorkItem(id, itemId);

        // 같은 글이면 아무것도 안 바꾼다. 버전보다 먼저 봐야 같은 저장이 두 번 와도 409가 안 난다
        String content = request.content().isBlank() ? "" : request.content();
        if (content.equals(workItem.getContent())) return new UpdatedItem(toItem(workItem), "already_done");
        if (workItem.getLockVersion() != request.lockVersion()) throw new BusinessException(STALE_VERSION);

        saveContent(workItem, content, member);

        // 글 내용은 남기지 않는다. 기록에 실패하면 위 저장도 모두 취소된다
        auditService.record(member, member.company.id(), "edited", handover.id(), "work_item", workItemId);
        // 같은 트랜잭션이라 작업본 저장이 취소되면 그래프 작업도 함께 취소된다
        workEditGraphJobRepository.enqueue(workItem.getCompanyId(), id, itemId, workItem.getLockVersion());

        return new UpdatedItem(toItem(workItem), null);
    }

    // ---- 권한 ----

    // 볼 수 있는지 확인한다. 순서: 404 -> 409 -> 403
    private void checkViewable(Handover handover, Member member) {
        String role = findRole(handover, member);

        if (APPROVED.equals(handover.status)) throw new BusinessException(DRAFT_VIEW_CLOSED);

        // 전환 전 C는 승인 요청 중일 때만 읽을 수 있다
        boolean viewable = isWriter(handover, role) || PENDING.equals(handover.status);
        if (!viewable) throw new BusinessException(FORBIDDEN);
    }

    // 고칠 수 있는지 확인한다. 순서: 404 -> 403 -> 409
    private void checkEditable(Handover handover, Member member) {
        String role = findRole(handover, member);

        if (!isWriter(handover, role)) throw new BusinessException(FORBIDDEN);
        if (PENDING.equals(handover.status)) throw new BusinessException(APPROVAL_PENDING);
        if (!DRAFTING.equals(handover.status)) throw new BusinessException(HANDOVER_NOT_DRAFTING);
    }

    // 작업본을 볼 수 있는 사람(작성자, C)의 역할. 없거나 종료된 건, B, 전환 뒤 A/A′는 404로 숨긴다
    private String findRole(Handover handover, Member member) {
        if (handover == null || !handover.active(sessions.now())) throw new BusinessException(NOT_FOUND);

        String role = handover.role(member);    // 다른 회사, 퇴사, 역할 없음이면 null
        if (role == null) throw new BusinessException(NOT_FOUND);

        boolean visible = isWriter(handover, role) || SUPERVISOR.equals(role);
        if (!visible) throw new BusinessException(NOT_FOUND);

        return role;
    }

    // 직접 작성 전환 전에는 A/A′, 전환 뒤에는 C가 쓴다
    private static boolean isWriter(Handover handover, String role) {
        return handover.direct() ? SUPERVISOR.equals(role) : WRITER_ROLES.contains(role);
    }

    // ---- 보기 ----

    // 초안 작업의 상태를 화면용 진행 단계로 바꾼다
    private String findDraftStatus(long handoverId) {
        return workDocumentQueryRepository.findLatestDraftStatus(handoverId)
                .map(jobStatus -> switch (jobStatus) {
                    case "succeeded" -> "ready";
                    case "failed" -> "failed";
                    default -> "generating";    // waiting, running
                })
                .orElse("not_started");         // 초안 작업이 아직 없음
    }

    // 초안 전에는 항목이 하나도 없어서 필수 문항 전체를 센다
    private static int countEmptyRequired(List<QuestionRow> questions, Map<Long, WorkItem> itemByQuestion) {
        int count = 0;

        for (QuestionRow question : questions) {
            WorkItem workItem = itemByQuestion.get(question.getQuestionId());
            boolean empty = workItem == null || workItem.getContent().isBlank();
            if (question.getRequired() && empty) count++;
        }

        return count;
    }

    private Rejection findLastRejection(long handoverId) {
        return approvalRequestRepository
                .findFirstByHandoverIdAndStatusOrderByRequestNoDesc(handoverId, REJECTED)
                .map(rejected -> new Rejection(rejected.getRejectReason(), toKst(rejected.getDecidedAt())))
                .orElse(null);
    }

    private List<Section> findSections(
            long handoverId,
            List<QuestionRow> questions,
            Map<Long, WorkItem> itemByQuestion
    ) {
        if (itemByQuestion.isEmpty()) return List.of();

        Map<Long, List<Source>> sourcesByItem = findSourcesByItem(handoverId);

        // 섹션 순서 -> 문항 순서로 조회한 결과를 그대로 묶는다
        Map<Integer, Section> sections = new LinkedHashMap<>();
        for (QuestionRow question : questions) {
            WorkItem workItem = itemByQuestion.get(question.getQuestionId());
            if (workItem == null) continue;

            sections.computeIfAbsent(
                            question.getSectionOrder(),
                            order -> new Section(question.getSectionName(), new ArrayList<>()))
                    .items()
                    .add(toItem(question, workItem, sourcesByItem));
        }

        return List.copyOf(sections.values());
    }

    private Map<Long, List<Source>> findSourcesByItem(long handoverId) {
        return workItemRepository.findSources(handoverId).stream()
                .collect(groupingBy(SourceRow::getWorkItemId, mapping(WorkDocumentService::toSource, toList())));
    }

    // ---- 고치기 ----

    // 항목이 하나도 없으면 초안 전이고, 다른 항목만 있으면 이 건의 항목이 아니다
    private WorkItem findWorkItem(long handoverId, long workItemId) {
        return workItemRepository.findByIdAndHandoverId(workItemId, handoverId).orElseThrow(() -> {
            boolean beforeDraft = workItemRepository.findByHandoverId(handoverId).isEmpty();
            return new BusinessException(beforeDraft ? DRAFT_NOT_READY : NOT_FOUND);
        });
    }

    private void saveContent(WorkItem workItem, String content, Member member) {
        OffsetDateTime now = sessions.now();
        long memberId = Long.parseLong(member.id());
        long handoverId = workItem.getHandoverId();

        workItem.edit(content, memberId, now);
        workItemRepository.saveAndFlush(workItem);    // 응답에 오른 lockVersion을 담으려고 바로 반영한다

        // 글을 비우면 출처도 지우고, 글을 쓰면 기다리던 보완 질문을 답한 것으로 바꾼다
        if (content.isEmpty()) {
            workItemRepository.deleteSources(handoverId, workItem.getId());
        } else {
            followupItemRepository.markAnswered(
                    workItem.getCompanyId(), handoverId, workItem.getQuestionId(), memberId, now);
        }
    }

    // ---- 응답으로 변환 ----

    // 고친 항목 하나를 API-029와 같은 모양으로 만든다
    private Item toItem(WorkItem workItem) {
        long handoverId = workItem.getHandoverId();
        QuestionRow question = workDocumentQueryRepository.findQuestions(handoverId).stream()
                .filter(row -> row.getQuestionId().equals(workItem.getQuestionId()))
                .findFirst()
                .orElseThrow();

        return toItem(question, workItem, findSourcesByItem(handoverId));
    }

    private static Item toItem(QuestionRow question, WorkItem workItem, Map<Long, List<Source>> sourcesByItem) {
        return new Item(
                String.valueOf(workItem.getId()),
                String.valueOf(question.getQuestionId()),
                question.getQuestionText(),
                question.getRequired(),
                workItem.getContent(),
                workItem.getSourceType(),
                sourcesByItem.getOrDefault(workItem.getId(), List.of()),
                workItem.getMaterialValue(),
                workItem.getLockVersion(),
                toKst(workItem.getUpdatedAt()));
    }

    private static Source toSource(SourceRow source) {
        Instant fileDatedAt = source.getFileDatedAt();

        return new Source(
                source.getFileName(),
                source.getLocation(),
                fileDatedAt == null ? null : fileDatedAt.atOffset(KST));
    }

    private static OffsetDateTime toKst(OffsetDateTime time) {
        return time == null ? null : time.withOffsetSameInstant(KST);
    }
}
