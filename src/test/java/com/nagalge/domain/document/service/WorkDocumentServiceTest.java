package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.document.dto.WorkDocumentDto.Item;
import com.nagalge.domain.document.dto.WorkDocumentDto.UpdateItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.UpdatedItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.WorkDocument;
import com.nagalge.domain.document.entity.ApprovalRequest;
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
import com.nagalge.global.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.BeanUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static com.nagalge.global.exception.ErrorCode.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)                 // Spring 없이 Mockito만으로 실행 (DB 필요 없음)
@MockitoSettings(strictness = Strictness.LENIENT)   // 준비한 답을 안 쓰는 테스트가 있어도 실패하지 않게
class WorkDocumentServiceTest {

    private static final String TOKEN = "token";
    private static final String HANDOVER_ID = "1";
    private static final String ITEM_ID = "101";
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 20, 10, 0, 0, 0, ZoneOffset.ofHours(9));

    @Mock Sessions sessions;
    @Mock HandoverRepository handoverRepository;
    @Mock WorkItemRepository workItemRepository;
    @Mock ApprovalRequestRepository approvalRequestRepository;
    @Mock WorkDocumentQueryRepository workDocumentQueryRepository;
    @Mock FollowupItemRepository followupItemRepository;
    @Mock AuditService auditService;
    @Mock WorkEditGraphJobRepository workEditGraphJobRepository;

    @InjectMocks WorkDocumentService workDocumentService;       // 위 가짜들을 넣어서 진짜 서비스를 만듦

    @Mock Member member;
    @Mock Handover handover;

    // 모든 테스트의 기본 상태: 로그인함, 진행 중인 건, 전환 전, 작성 중, 데이터 없음
    @BeforeEach
    void setUp() {
        when(sessions.current(TOKEN)).thenReturn(member);
        when(sessions.now()).thenReturn(NOW);
        when(handoverRepository.find(HANDOVER_ID)).thenReturn(handover);
        when(handover.id()).thenReturn(HANDOVER_ID);
        when(handover.isActive(NOW)).thenReturn(true);
        when(handover.isDirect()).thenReturn(false);
        handover.status = "drafting";               // public 필드라 직접 넣음

        when(workDocumentQueryRepository.findQuestions(anyLong())).thenReturn(List.of());
        when(workDocumentQueryRepository.findLatestDraftStatus(anyLong())).thenReturn(Optional.empty());
        when(workItemRepository.findByHandoverId(anyLong())).thenReturn(List.of());
        when(workItemRepository.findSources(anyLong())).thenReturn(List.of());
        when(approvalRequestRepository.findFirstByHandoverIdAndStatusOrderByRequestNoDesc(anyLong(), eq("rejected")))
                .thenReturn(Optional.empty());
    }

    // ───────── 권한: 오류 ─────────

    @Test
    @DisplayName("401: 로그인 안 함")
    void unauthenticated() {
        when(sessions.current(TOKEN)).thenThrow(new BusinessException(UNAUTHENTICATED));
        assertError(UNAUTHENTICATED);
    }

    @Test
    @DisplayName("404: 건 없음")
    void notFound() {
        when(handoverRepository.find(HANDOVER_ID)).thenReturn(null);
        assertError(NOT_FOUND);
    }

    @Test
    @DisplayName("404: 종료된 건")
    void closed() {
        role("predecessor");
        when(handover.isActive(NOW)).thenReturn(false);
        assertError(NOT_FOUND);
    }

    @Test
    @DisplayName("404: 역할 없음 (다른 회사, 퇴사, 건과 무관)")
    void noRole() {
        role(null);
        assertError(NOT_FOUND);
    }

    @Test
    @DisplayName("404: 후임자 B")
    void successor() {
        role("successor");
        assertError(NOT_FOUND);
    }

    @Test
    @DisplayName("404: 직접 작성 전환 뒤 A")
    void predecessorAfterDirect() {
        role("predecessor");
        when(handover.isDirect()).thenReturn(true);
        assertError(NOT_FOUND);
    }

    @Test
    @DisplayName("409: 승인된 건")
    void approved() {
        role("predecessor");
        handover.status = "approved";
        assertError(DRAFT_VIEW_CLOSED);
    }

    @Test
    @DisplayName("403: 전환 전 C가 작성 중인 건을 봄")
    void supervisorWhileDrafting() {
        role("supervisor");
        assertError(FORBIDDEN);
    }

    // ───────── 권한: 200 ─────────

    @Test
    @DisplayName("200: 작성자 A′(재직 전임자)")
    void currentPredecessor() {
        role("active_predecessor");
        assertThat(workDocumentService.get(TOKEN, HANDOVER_ID)).isNotNull();
    }

    @Test
    @DisplayName("200: 전환 뒤 C는 작성자")
    void supervisorAfterDirect() {
        role("supervisor");
        when(handover.isDirect()).thenReturn(true);
        assertThat(workDocumentService.get(TOKEN, HANDOVER_ID)).isNotNull();
    }

    @Test
    @DisplayName("200: 검토 중이면 전환 전 C도 읽기 전용으로 봄")
    void supervisorReviewReadOnly() {
        role("supervisor");
        handover.status = "approval_pending";

        WorkDocument result = workDocumentService.get(TOKEN, HANDOVER_ID);

        assertThat(result.locked()).isTrue();
    }

    // ───────── 응답 조립 ─────────

    @Test
    @DisplayName("초안 전: sections는 비고, 빈 필수 항목 수 = 필수 문항 수")
    void beforeDraft() {
        role("predecessor");
        List<QuestionRow> questions = List.of(
                question(10L, 1, "업무 개요", 1, "담당 업무", true),
                question(11L, 1, "업무 개요", 2, "참고 사항", false),
                question(12L, 2, "정산", 1, "결제일", true));
        when(workDocumentQueryRepository.findQuestions(1L)).thenReturn(questions);
        WorkDocument result = workDocumentService.get(TOKEN, HANDOVER_ID);

        assertThat(result.sections()).isEmpty();
        assertThat(result.emptyRequiredCount()).isEqualTo(2);
        assertThat(result.draftStatus()).isEqualTo("not_started");
        assertThat(result.locked()).isFalse();
        assertThat(result.lastRejection()).isNull();
    }

    @Test
    @DisplayName("초안 뒤: 섹션 순서대로 묶고, 출처를 붙이고, 빈 필수 항목을 셈")
    void afterDraft() {
        role("predecessor");
        List<QuestionRow> questions = List.of(
                question(10L, 1, "업무 개요", 1, "담당 업무", true),
                question(11L, 1, "업무 개요", 2, "주요 거래처", true),
                question(12L, 2, "정산", 1, "결제일", true));
        List<WorkItem> items = List.of(
                item(101L, 10L, "급여 정산"),
                item(102L, 11L, " "),               // 비어 있음 → 빈 필수 항목
                item(103L, 12L, "매월 15일"));
        List<SourceRow> sources = List.of(
                source(101L, "업무분장.xlsx", "Sheet1!A3"),
                source(101L, "메일.eml", "본문 2문단"));
        when(workDocumentQueryRepository.findQuestions(1L)).thenReturn(questions);
        when(workItemRepository.findByHandoverId(1L)).thenReturn(items);
        when(workItemRepository.findSources(1L)).thenReturn(sources);
        when(workDocumentQueryRepository.findLatestDraftStatus(1L)).thenReturn(Optional.of("succeeded"));

        WorkDocument result = workDocumentService.get(TOKEN, HANDOVER_ID);

        assertThat(result.draftStatus()).isEqualTo("ready");
        assertThat(result.emptyRequiredCount()).isEqualTo(1);
        assertThat(result.sections()).extracting("name").containsExactly("업무 개요", "정산");

        Item first = result.sections().get(0).items().get(0);
        assertThat(first.workItemId()).isEqualTo("101");
        assertThat(first.text()).isEqualTo("담당 업무");
        assertThat(first.sources()).extracting("fileName").containsExactly("업무분장.xlsx", "메일.eml");
    }

    @Test
    @DisplayName("초안 생성 중: jobs가 running이면 generating")
    void draftRunning() {
        role("predecessor");
        when(workDocumentQueryRepository.findLatestDraftStatus(1L)).thenReturn(Optional.of("running"));

        assertThat(workDocumentService.get(TOKEN, HANDOVER_ID).draftStatus()).isEqualTo("generating");
    }

    @Test
    @DisplayName("최근 반려 사유와 시각을 돌려줌")
    void lastRejection() {
        role("predecessor");
        OffsetDateTime rejectedAt = NOW.minusDays(1);
        ApprovalRequest rejected = mock(ApprovalRequest.class);
        when(rejected.getRejectReason()).thenReturn("거래처 연락처 빠짐");
        when(rejected.getDecidedAt()).thenReturn(rejectedAt);
        when(approvalRequestRepository.findFirstByHandoverIdAndStatusOrderByRequestNoDesc(1L, "rejected"))
                .thenReturn(Optional.of(rejected));

        WorkDocument result = workDocumentService.get(TOKEN, HANDOVER_ID);

        assertThat(result.lastRejection().reason()).isEqualTo("거래처 연락처 빠짐");
        assertThat(result.lastRejection().rejectedAt()).isEqualTo(rejectedAt);
    }

    // ───────── API-030 고치기: 오류 ─────────

    @Test
    @DisplayName("고치기 401: 로그인 안 함")
    void updateUnauthenticated() {
        assertThatThrownBy(() -> workDocumentService.update(null, HANDOVER_ID, ITEM_ID, new UpdateItem("새 글", 4)))
                .extracting("errorCode").isEqualTo(UNAUTHENTICATED);
    }

    @Test
    @DisplayName("고치기 404: 건 번호나 항목 번호의 형식이 틀림")
    void updateInvalidId() {
        role("predecessor");
        for (String[] ids : new String[][]{{"abc", ITEM_ID}, {HANDOVER_ID, "abc"}}) {
            assertThatThrownBy(() -> workDocumentService.update(TOKEN, ids[0], ids[1], new UpdateItem("새 글", 4)))
                    .extracting("errorCode").isEqualTo(NOT_FOUND);
        }
    }

    @Test
    @DisplayName("고치기 404: 후임자 B, 역할 없음")
    void updateInvisible() {
        savedItem("월말 정산", "material");
        role("successor");
        assertUpdateError(NOT_FOUND);
        role(null);
        assertUpdateError(NOT_FOUND);
    }

    @Test
    @DisplayName("고치기 404: 직접 작성 전환 뒤 A")
    void updatePredecessorAfterDirect() {
        savedItem("월말 정산", "material");
        role("predecessor");
        when(handover.isDirect()).thenReturn(true);
        assertUpdateError(NOT_FOUND);
    }

    @Test
    @DisplayName("고치기 403: 전환 전 C는 검토 중에도 못 고침")
    void updateSupervisorBeforeDirect() {
        savedItem("월말 정산", "material");
        role("supervisor");
        assertUpdateError(FORBIDDEN);
        handover.status = "approval_pending";
        assertUpdateError(FORBIDDEN);
    }

    @Test
    @DisplayName("고치기 409: 승인 요청 중, 승인된 건")
    void updateNotDrafting() {
        savedItem("월말 정산", "material");
        role("predecessor");
        handover.status = "approval_pending";
        assertUpdateError(APPROVAL_PENDING);
        handover.status = "approved";
        assertUpdateError(HANDOVER_NOT_DRAFTING);
    }

    @Test
    @DisplayName("고치기 409: 초안 전이라 항목이 하나도 없음")
    void updateBeforeDraft() {
        role("predecessor");
        assertUpdateError(DRAFT_NOT_READY);
    }

    @Test
    @DisplayName("고치기 404: 초안은 있지만 이 건의 항목이 아님")
    void updateUnknownItem() {
        role("predecessor");
        List<WorkItem> others = List.of(item(999L, 99L, "다른 항목"));
        when(workItemRepository.findByHandoverId(1L)).thenReturn(others);
        assertUpdateError(NOT_FOUND);
    }

    @Test
    @DisplayName("고치기 409: 다른 창에서 먼저 저장해 버전이 다르면 먼저 저장한 글을 지킴")
    void updateStaleVersion() {
        WorkItem saved = savedItem("다른 창에서 쓴 글", "member");
        role("predecessor");

        assertThatThrownBy(() -> workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("늦은 글", 3)))
                .extracting("errorCode").isEqualTo(STALE_VERSION);

        assertThat(saved.getContent()).isEqualTo("다른 창에서 쓴 글");
        assertNothingSaved();
    }

    // ───────── API-030 고치기: 저장 ─────────

    @Test
    @DisplayName("고치기 200: 사람이 쓴 글로 바꾸고, 고치기 전 글을 자료 쪽 값으로 남기고, 질문을 답함으로 바꿈")
    void updateSaves() {
        WorkItem saved = savedItem("월말 정산", "material");
        role("predecessor");

        UpdatedItem result = workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("월말 정산과 대금 지급", 4));

        assertThat(result.notice()).isNull();
        assertThat(result.workItem().content()).isEqualTo("월말 정산과 대금 지급");
        assertThat(result.workItem().sourceType()).isEqualTo("member");
        assertThat(result.workItem().materialValue()).isEqualTo("월말 정산");
        assertThat(result.workItem().text()).isEqualTo("담당 업무");
        assertThat(saved.getUpdatedBy()).isEqualTo(7L);
        assertThat(saved.getUpdatedAt()).isEqualTo(NOW);

        // 건을 회원보다 먼저 잠그고, 저장한 뒤 감사 기록을 남긴다
        InOrder order = inOrder(
                handoverRepository, sessions, workItemRepository, followupItemRepository,
                auditService, workEditGraphJobRepository);
        order.verify(handoverRepository).lockHandover(1L);
        order.verify(sessions).current(TOKEN);
        order.verify(workItemRepository).saveAndFlush(saved);
        order.verify(followupItemRepository).markAnswered(5L, 1L, 10L, 7L, NOW);
        order.verify(auditService).record(member, "5", "edited", HANDOVER_ID, "work_item", ITEM_ID);
        order.verify(workEditGraphJobRepository).enqueue(5L, 1L, 101L, saved.getLockVersion());
        verify(workItemRepository, never()).deleteSources(anyLong(), anyLong());
    }

    @Test
    @DisplayName("고치기 200: 자료 쪽 값과 같은 글로 되돌리면 '자료와 다름'을 지움")
    void updateBackToMaterialValue() {
        WorkItem saved = savedItem("월말 정산", "material");
        role("predecessor");

        workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("고친 글", 4));
        workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("또 고친 글", 4));
        assertThat(saved.getMaterialValue()).isEqualTo("월말 정산");

        workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("월말 정산", 4));
        assertThat(saved.getMaterialValue()).isNull();
        assertThat(saved.getSourceType()).isEqualTo("member");
    }

    @Test
    @DisplayName("고치기 200: 띄어쓰기만 보내면 빈칸으로 돌리고 출처를 지우며, 대기 질문은 그대로 둠")
    void updateClears() {
        savedItem("월말 정산", "material");
        role("predecessor");

        Item result = workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("  ", 4)).workItem();

        assertThat(result.content()).isEmpty();
        assertThat(result.sourceType()).isNull();
        assertThat(result.materialValue()).isNull();
        verify(workItemRepository).deleteSources(1L, 101L);
        verify(followupItemRepository, never()).markAnswered(anyLong(), anyLong(), anyLong(), anyLong(), any());
        verify(auditService).record(member, "5", "edited", HANDOVER_ID, "work_item", ITEM_ID);
    }

    @Test
    @DisplayName("고치기 200: 같은 글이면 버전이 옛날 값이어도 아무것도 안 바꾸고 already_done")
    void updateSameContent() {
        savedItem("월말 정산", "member");
        role("predecessor");

        UpdatedItem result = workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("월말 정산", 3));

        assertThat(result.notice()).isEqualTo("already_done");
        assertThat(result.workItem().lockVersion()).isEqualTo(4);
        assertNothingSaved();
    }

    @Test
    @DisplayName("고치기 200: 전환 뒤 C가 저장함")
    void updateSupervisorAfterDirect() {
        savedItem("", null);
        role("supervisor");
        when(handover.isDirect()).thenReturn(true);

        Item result = workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("모름", 4)).workItem();

        assertThat(result.content()).isEqualTo("모름");
        assertThat(result.sourceType()).isEqualTo("member");
        assertThat(result.materialValue()).isNull();
    }

    // ───────── 도우미 ─────────

    private void role(String role) {
        when(handover.role(member)).thenReturn(role);
    }

    private void assertUpdateError(ErrorCode code) {
        assertThatThrownBy(() -> workDocumentService.update(TOKEN, HANDOVER_ID, ITEM_ID, new UpdateItem("새 글", 4)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(code);
        assertNothingSaved();
    }

    private void assertNothingSaved() {
        verify(workItemRepository, never()).saveAndFlush(any());
        verify(workItemRepository, never()).deleteSources(anyLong(), anyLong());
        verifyNoInteractions(followupItemRepository, auditService, workEditGraphJobRepository);
    }

    // 버전 4로 저장된 항목. edit()이 실제로 돌아야 해서 가짜가 아닌 진짜 엔티티를 쓴다
    private WorkItem savedItem(String content, String sourceType) {
        WorkItem workItem = BeanUtils.instantiateClass(WorkItem.class);
        ReflectionTestUtils.setField(workItem, "id", 101L);
        ReflectionTestUtils.setField(workItem, "companyId", 5L);
        ReflectionTestUtils.setField(workItem, "handoverId", 1L);
        ReflectionTestUtils.setField(workItem, "questionId", 10L);
        ReflectionTestUtils.setField(workItem, "content", content);
        ReflectionTestUtils.setField(workItem, "sourceType", sourceType);
        ReflectionTestUtils.setField(workItem, "lockVersion", 4);
        when(workItemRepository.findByIdAndHandoverId(101L, 1L)).thenReturn(Optional.of(workItem));

        List<QuestionRow> questions = List.of(question(10L, 1, "업무 개요", 1, "담당 업무", true));
        when(workDocumentQueryRepository.findQuestions(1L)).thenReturn(questions);

        member.company = mock(Member.Company.class);
        when(member.company.id()).thenReturn("5");
        when(member.id()).thenReturn("7");
        return workItem;
    }

    private void assertError(ErrorCode code) {
        assertThatThrownBy(() -> workDocumentService.get(TOKEN, HANDOVER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(code);
    }

    private QuestionRow question(Long id, int sectionOrder, String sectionName,
                                 int questionOrder, String text, boolean required) {
        QuestionRow question = mock(QuestionRow.class);
        when(question.getQuestionId()).thenReturn(id);
        when(question.getSectionOrder()).thenReturn(sectionOrder);
        when(question.getSectionName()).thenReturn(sectionName);
        when(question.getQuestionOrder()).thenReturn(questionOrder);
        when(question.getQuestionText()).thenReturn(text);
        when(question.getRequired()).thenReturn(required);
        return question;
    }

    private WorkItem item(Long id, Long questionId, String content) {
        WorkItem workItem = mock(WorkItem.class);
        when(workItem.getId()).thenReturn(id);
        when(workItem.getQuestionId()).thenReturn(questionId);
        when(workItem.getContent()).thenReturn(content);
        when(workItem.getSourceType()).thenReturn("material");
        when(workItem.getUpdatedAt()).thenReturn(NOW);
        return workItem;
    }

    private SourceRow source(Long workItemId, String fileName, String location) {
        SourceRow source = mock(SourceRow.class);
        when(source.getWorkItemId()).thenReturn(workItemId);
        when(source.getFileName()).thenReturn(fileName);
        when(source.getLocation()).thenReturn(location);
        when(source.getFileDatedAt()).thenReturn(Instant.parse("2026-11-01T00:00:00Z"));
        return source;
    }
}
