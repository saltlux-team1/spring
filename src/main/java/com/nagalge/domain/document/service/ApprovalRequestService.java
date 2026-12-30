package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.document.dto.ApprovalContent;
import com.nagalge.domain.document.dto.ApprovalContent.Item;
import com.nagalge.domain.document.dto.ApprovalContent.Section;
import com.nagalge.domain.document.dto.ApprovalContent.Source;
import com.nagalge.domain.document.dto.ApprovalDto.CurrentRequest;
import com.nagalge.domain.document.dto.ApprovalDto.Requested;
import com.nagalge.domain.document.dto.ApprovalDto.RequestedContent;
import com.nagalge.domain.document.dto.ApprovalDto.RequestedCopy;
import com.nagalge.domain.document.dto.ApprovalDto.RequestedItem;
import com.nagalge.domain.document.dto.ApprovalDto.RequestedSection;
import com.nagalge.domain.document.dto.ApprovalDto.RequestedSource;
import com.nagalge.domain.document.entity.ApprovalRequest;
import com.nagalge.domain.document.entity.WorkItem;
import com.nagalge.domain.document.repository.ApprovalRequestRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository.QuestionRow;
import com.nagalge.domain.document.repository.WorkItemRepository;
import com.nagalge.domain.document.repository.WorkItemRepository.CitedSourceRow;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.entity.HandoverAccess;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.nagalge.global.exception.ErrorCode.*;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;

/** API-033 승인 요청 (SUBM-001, NOTI-001), API-034 승인 요청본 보기 (SUBM-002). 지금 작업본을 복사해 승인 요청본으로 잠근다. */
@Service
@Transactional
@RequiredArgsConstructor
public class ApprovalRequestService {

    private static final Set<String> WRITER_ROLES =
            Set.of(HandoverAccess.PREDECESSOR, HandoverAccess.ACTIVE_PREDECESSOR);
    private static final String MATERIAL_VALUE = "material_value";
    private static final String REVIEWED = "reviewed";    // 감사 기록의 행동. C가 요청본을 열었다
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final HandoverService handoverService;
    private final ApprovalRequestRepository approvalRequestRepository;
    private final WorkItemRepository workItemRepository;
    private final WorkDocumentQueryRepository workDocumentQueryRepository;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    /** API-033 승인 요청 */
    public Requested request(String token, String handoverId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);

        // 작업본 저장·직접 작성 전환·자료 처리와 겹치면 먼저 저장된 쪽을 따른다.
        // 항상 건을 먼저, 회원을 나중에 잠근다. -> 순서가 섞이면 두 요청이 서로를 기다리다 둘 다 멈춘다
        handoverRepository.lockHandover(Sessions.parseId(handoverId));
        Member member = sessions.current(token);
        // 같은 요청이 다시 와도, 저장해 둔 응답을 주기 전에 권한부터 다시 확인한다
        Handover handover = findWritable(handoverId, member);

        return sessions.once(
                member,
                "requestApproval/" + handoverId,
                key,
                null,
                Requested.class,
                () -> createRequest(member, handover));
    }

    /** API-034 승인 요청본 보기. C가 열 때마다 검토 기록을 남긴다 */
    public CurrentRequest getCurrent(String memberId, String handoverId) {
        // 저장한 요청본은 바뀌지 않고 승인할 때 상태를 다시 확인하므로 건을 잠그지 않는다
        Member member = sessions.currentForRead(memberId);
        Handover handover = handoverRepository.find(handoverId);
        String role = findViewerRole(handover, member);

        // 볼 수 없는 사람이 409를 보고 건이 있는 것을 알지 못하게, 권한을 확인한 뒤에 상태를 본다
        if (!Handover.APPROVAL_PENDING.equals(handover.status)) throw new BusinessException(ALREADY_CHANGED);
        ApprovalRequest request = findPending(handover);

        // 기록을 저장하지 못하면 503으로 끝나고 요청본도 보여 주지 않는다
        if (Member.SUPERVISOR.equals(role)) {
            auditService.record(
                    member,
                    handover.company.id(),
                    REVIEWED,
                    handover.id(),
                    "approval_request",
                    request.getId().toString());
        }

        return new CurrentRequest(toRequestedCopy(handover, request));
    }

    private Requested createRequest(Member member, Handover handover) {
        // 이미 요청 중이면 요청본과 알림을 새로 만들지 않는다
        if (Handover.APPROVAL_PENDING.equals(handover.status)) {
            return toRequested(handover, findPending(handover), "already_done");
        }

        if (!Handover.DRAFTING.equals(handover.status)) throw new BusinessException(HANDOVER_NOT_DRAFTING);
        // 처리 중에는 초안이 없을 수 있어서 초안이 없다는 안내보다 먼저 알린다
        if (Handover.MATERIAL_PROCESSING.equals(handover.materialStatus)) {
            throw new BusinessException(MATERIAL_PROCESSING);
        }

        ApprovalContent content = copyWorkDocument(Long.parseLong(handover.id()));

        approvalRequestRepository.createRequest(
                Long.parseLong(handover.company.id()),
                Long.parseLong(handover.id()),
                objectMapper.writeValueAsString(content),
                Long.parseLong(member.id()),
                sessions.now());

        // 건 상태 변경과 C 알림. review는 C만 부를 수 있어서 위에서 작성자를 확인하고 이 건의 C를 넘긴다
        handoverService.review(handover.owner(), handover.id(), Handover.APPROVAL_PENDING);

        return toRequested(handover, findPending(handover), null);
    }

    // 건을 찾고 그 건에 대해 지금 작성할 수 있는 사람인지 확인
    // 건이 없거나 볼 수 없으면 404, 볼 수 있지만 지금 쓰는 사람이 아니면 403
    private Handover findWritable(String handoverId, Member member) {
        Handover handover = handoverRepository.find(handoverId);
        if (handover == null || !handover.isActive(sessions.now())) throw new BusinessException(NOT_FOUND);

        String role = handover.role(member);
        if (role == null) throw new BusinessException(NOT_FOUND);

        if (!isWriter(handover, role)) throw new BusinessException(FORBIDDEN);

        return handover;
    }

    // 요청본을 볼 수 있는 사람(작성자, C)의 역할. 없거나 종료된 건, B, 전환 뒤 A/A'는 404로 숨긴다
    private String findViewerRole(Handover handover, Member member) {
        if (handover == null || !handover.isActive(sessions.now())) throw new BusinessException(NOT_FOUND);

        String role = handover.role(member);    // 다른 회사, 퇴사, 역할 없음이면 null
        if (role == null) throw new BusinessException(NOT_FOUND);

        boolean visible = isWriter(handover, role) || Member.SUPERVISOR.equals(role);
        if (!visible) throw new BusinessException(NOT_FOUND);

        return role;
    }

    // 직접 작성 전환 전에는 A/A', 전환 뒤에는 C가 쓴다
    private static boolean isWriter(Handover handover, String role) {

        return handover.isDirect() ? Member.SUPERVISOR.equals(role) : WRITER_ROLES.contains(role);
    }

    // 지금 승인을 기다리는 요청본을 DB에서 찾아옴
    private ApprovalRequest findPending(Handover handover) {

        return approvalRequestRepository
                .findFirstByHandoverIdAndStatusOrderByRequestNoDesc(
                        Long.valueOf(handover.id()), ApprovalRequest.REQUESTED)
                .orElseThrow(() -> new BusinessException(ALREADY_CHANGED));
    }

    // ---- 작업본 -> 저장할 사본(승인요청본) ----

    private ApprovalContent copyWorkDocument(long handoverId) {
        Map<Long, WorkItem> itemByQuestion = workItemRepository.findByHandoverId(handoverId).stream()
                .collect(toMap(WorkItem::getQuestionId, workItem -> workItem));
        if (itemByQuestion.isEmpty()) throw new BusinessException(DRAFT_NOT_READY);

        List<QuestionRow> questions = workDocumentQueryRepository.findQuestions(handoverId);
        checkRequiredItems(questions, itemByQuestion);

        Map<Long, List<CitedSourceRow>> sourcesByItem = workItemRepository.findCitedSources(handoverId).stream()
                .collect(groupingBy(CitedSourceRow::getWorkItemId));

        // 섹션 순서 -> 문항 순서로 조회한 결과를 그대로 묶는다
        Map<Integer, Section> sections = new LinkedHashMap<>();
        for (QuestionRow question : questions) {
            WorkItem workItem = itemByQuestion.get(question.getQuestionId());
            if (workItem == null) continue;

            sections.computeIfAbsent(
                            question.getSectionOrder(),
                            order -> new Section(question.getSectionName(), new ArrayList<>()))
                    .items()
                    .add(toItem(question, workItem, sourcesByItem.getOrDefault(workItem.getId(), List.of())));
        }

        return new ApprovalContent(List.copyOf(sections.values()), List.of());
    }

    // 빈 필수 문항이 하나라도 있으면 그 문항 번호를 모두 알려준다
    private static void checkRequiredItems(List<QuestionRow> questions, Map<Long, WorkItem> itemByQuestion) {
        List<FieldErrorDetail> emptyItems = new ArrayList<>();

        for (QuestionRow question : questions) {
            WorkItem workItem = itemByQuestion.get(question.getQuestionId());
            boolean empty = workItem == null || workItem.getContent().isBlank();
            if (question.getRequired() && empty) {
                emptyItems.add(new FieldErrorDetail(question.getQuestionId().toString(), "required"));
            }
        }

        if (!emptyItems.isEmpty()) throw new BusinessException(REQUIRED_ITEMS_EMPTY, emptyItems);
    }

    private static Item toItem(QuestionRow question, WorkItem workItem, List<CitedSourceRow> sources) {

        return new Item(
                question.getQuestionId().toString(),
                question.getQuestionText(),
                question.getRequired(),
                workItem.getContent(),
                workItem.getSourceType(),
                workItem.getMaterialValue(),
                sources.stream().map(source -> toSource(source, workItem)).distinct().toList());
    }

    private static Source toSource(CitedSourceRow source, WorkItem workItem) {
        // 작성자가 고친 글이면 자료는 고치기 전 값의 근거다. 그대로 두면 베타봇이 고친 글의 근거로 자료를 댄다
        String target = workItem.getMaterialValue() == null ? source.getTarget() : MATERIAL_VALUE;

        return new Source(
                source.getChunkId().toString(),
                target,
                source.getFileName(),
                source.getLocation(),
                source.getFileDatedAt() == null ? null : source.getFileDatedAt().atOffset(KST));
    }

    // ---- 저장한 사본 -> 응답 ----

    private Requested toRequested(Handover handover, ApprovalRequest request, String notice) {

        return new Requested(handover.id(), toRequestedCopy(handover, request), notice);
    }

    private RequestedCopy toRequestedCopy(Handover handover, ApprovalRequest request) {
        // 응답도 저장한 사본에서 만든다. 작업본이 바뀌어도 요청 당시 내용이 나온다
        ApprovalContent content = objectMapper.readValue(
                approvalRequestRepository.findContent(request.getId()), ApprovalContent.class);

        return new RequestedCopy(
                request.getId().toString(),
                request.getRequestNo(),
                request.getStatus(),
                toKst(request.getRequestedAt()),
                findRequesterRole(handover, request),
                toRequestedContent(content),
                request.getRejectReason(),
                toKst(request.getDecidedAt()));
    }

    private static String findRequesterRole(Handover handover, ApprovalRequest request) {

        return handover.access.stream()
                .filter(access -> access.member.id().equals(request.getRequestedBy().toString()))
                .map(access -> access.role)
                .findFirst()
                .orElseThrow();
    }

    private static RequestedContent toRequestedContent(ApprovalContent content) {
        List<RequestedSection> sections = content.sections().stream()
                .map(section -> new RequestedSection(
                        section.name(),
                        section.items().stream().map(ApprovalRequestService::toRequestedItem).toList()))
                .toList();

        return new RequestedContent(sections, content.qaPairs());
    }

    private static RequestedItem toRequestedItem(Item item) {
        List<RequestedSource> sources = item.sources().stream()
                .map(source -> new RequestedSource(
                        source.fileName(), source.location(), toKst(source.fileDatedAt())))
                .distinct()
                .toList();

        return new RequestedItem(
                item.questionId(),
                item.text(),
                item.required(),
                item.content(),
                item.sourceType(),
                sources,
                item.materialValue() != null);
    }

    private static OffsetDateTime toKst(OffsetDateTime time) {

        return time == null ? null : time.withOffsetSameInstant(KST);
    }
}
