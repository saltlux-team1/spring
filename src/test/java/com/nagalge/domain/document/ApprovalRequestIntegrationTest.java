package com.nagalge.domain.document;

import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Citation;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Item;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.service.GraphApprovalService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** API-033 승인 요청, API-034 승인 요청본 보기. 실제 요청과 테스트 DB로 확인한다. 초안(JOB-06)은 SQL로 넣는다 */
@SpringBootTest
@AutoConfigureMockMvc
class ApprovalRequestIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accountService;
    @Autowired CompanyRepository companyRepository;
    @Autowired HandoverRepository handoverRepository;
    @Autowired TransactionTemplate transactions;
    @MockitoSpyBean GraphApprovalService graph;
    @MockitoSpyBean AuditService auditService;

    private long company;
    private long handover;
    private long requiredQuestion;
    private long optionalQuestion;
    private long workItem;
    private long chunk;
    private Member supervisor;
    private Member writer;
    private Member successor;
    private Cookie cookie;

    /* 필수 문항은 AI가 자료로 채웠고 선택 문항은 비어 있는, 작성 중인 건 */
    @BeforeEach
    void setup() throws Exception {
        Member.Company saved = companyRepository.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        supervisor = member(saved);
        writer = member(saved);
        successor = member(saved);
        jdbc.update("update members set is_supervisor = true where id = ?", id(supervisor));
        cookie = login(writer);

        handover = handover("predecessor");
        requiredQuestion = question(1, "담당 업무", true);
        optionalQuestion = question(2, "참고 사항", false);
        workItem = workItem(requiredQuestion, "월말 정산", "material");
        workItem(optionalQuestion, "", null);
        chunk = source(workItem);
    }

    /* 감사 기록은 1년 동안 지울 수 없어서, 기록이 가리키는 회원과 회사도 남긴다 */
    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handover_documents where company_id = ?", company);
        jdbc.update("delete from handovers where company_id = ?", company);
    }

    // ---- 요청 ----

    @Test
    @DisplayName("201: 작업본의 사본을 잠그고 C에게만 알린다")
    void createsRequest() throws Exception {
        request().andExpect(status().isCreated())
                .andExpect(jsonPath("$.handoverId").doesNotExist())
                .andExpect(jsonPath("$.notice").doesNotExist())
                .andExpect(jsonPath("$.approvalRequest.id").isString())
                .andExpect(jsonPath("$.approvalRequest.requestNo").value(1))
                .andExpect(jsonPath("$.approvalRequest.status").value("requested"))
                .andExpect(jsonPath("$.approvalRequest.requestedAt").value(endsWith("+09:00")))
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("predecessor"))
                .andExpect(jsonPath("$.approvalRequest.rejectReason").isEmpty())
                .andExpect(jsonPath("$.approvalRequest.decidedAt").isEmpty())
                .andExpect(jsonPath("$.approvalRequest.content.qaPairs").isEmpty())
                .andExpect(jsonPath("$.approvalRequest.content.sections.length()").value(1))
                .andExpect(jsonPath("$.approvalRequest.content.sections[0].name").value("업무"))
                .andExpect(jsonPath(item(0) + ".questionId").value(String.valueOf(requiredQuestion)))
                .andExpect(jsonPath(item(0) + ".text").value("담당 업무"))
                .andExpect(jsonPath(item(0) + ".required").value(true))
                .andExpect(jsonPath(item(0) + ".content").value("월말 정산"))
                .andExpect(jsonPath(item(0) + ".sourceType").value("material"))
                .andExpect(jsonPath(item(0) + ".differsFromMaterial").value(false))
                .andExpect(jsonPath(item(0) + ".sources[0].fileName").value("정산.txt"))
                .andExpect(jsonPath(item(0) + ".sources[0].location").value("첫 줄"))
                .andExpect(jsonPath(item(0) + ".sources[0].fileDatedAt").value("2026-11-03T05:00:00+09:00"))
                .andExpect(jsonPath(item(0) + ".sources[0].chunkId").doesNotExist())
                .andExpect(jsonPath(item(1) + ".content").value(""))
                .andExpect(jsonPath(item(1) + ".required").value(false));

        assertRequestedOnce();
        assertEquals(1, count("approval_requests where requested_by = " + writer.id() + " and decided_at is null"));
        assertEquals(1, count("notifications where kind = 'approval_request' and member_id = " + supervisor.id()));
        // 승인 요청은 감사 기록 대상이 아니다 (SUBM-001)
        assertEquals(0, count("audit_logs"));

        JsonNode source = savedItem(0).at("/sources/0");
        assertEquals(String.valueOf(chunk), source.at("/chunkId").asString());
        assertEquals("content", source.at("/target").asString());
    }

    @Test
    @DisplayName("작성자가 고친 글이면 자료를 고치기 전 값의 근거로 저장한다")
    void marksSourceOfEditedItem() throws Exception {
        edit("월말 정산과 대금 지급");

        request().andExpect(status().isCreated())
                .andExpect(jsonPath(item(0) + ".content").value("월말 정산과 대금 지급"))
                .andExpect(jsonPath(item(0) + ".sourceType").value("member"))
                .andExpect(jsonPath(item(0) + ".differsFromMaterial").value(true));

        assertEquals("월말 정산", savedItem(0).at("/materialValue").asString());
        assertEquals("material_value", savedItem(0).at("/sources/0/target").asString());
    }

    @Test
    @DisplayName("요청본을 그대로 승인(API-036)할 수 있고 고친 글의 근거는 작성자가 된다")
    void requestCanBeApproved() throws Exception {
        doNothing().when(graph).prepare(any(), any(), any());
        doNothing().when(graph).publish(any(), any());
        doReturn(true).when(graph).rollbackPending(any(), any());
        edit("월말 정산과 대금 지급");
        String requestId = json.readTree(body(request())).at("/approvalRequest/id").asString();

        mvc.perform(post("/api/v1/handovers/{id}/approval-requests/{requestId}/approve", handover, requestId)
                        .cookie(login(supervisor)).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handoverStatus").value("approved"));

        ArgumentCaptor<GraphApprovalSnapshot> snapshot = ArgumentCaptor.forClass(GraphApprovalSnapshot.class);
        verify(graph).prepare(any(), any(), snapshot.capture());
        // 비워 둔 선택 문항은 넣지 않는다
        String questionId = String.valueOf(requiredQuestion);
        assertEquals(List.of(new Item(questionId, "담당 업무", "월말 정산과 대금 지급", "월말 정산", List.of(
                new Citation(Target.MATERIAL_VALUE, Kind.MATERIAL, String.valueOf(chunk), "정산.txt", "첫 줄",
                        "2026-11-03"),
                new Citation(Target.CONTENT, Kind.AUTHOR, questionId, null, null, null)))
        ), snapshot.getValue().items());

        // 승인된 건에는 다시 요청할 수 없다
        expect(request(), 409, "HANDOVER_NOT_DRAFTING");
    }

    @Test
    @DisplayName("반려된 뒤 다시 요청하면 다음 번호의 요청본을 만든다")
    void createsNextRequestAfterRejection() throws Exception {
        request().andExpect(status().isCreated());
        reject();

        request().andExpect(status().isCreated())
                .andExpect(jsonPath("$.approvalRequest.requestNo").value(2))
                .andExpect(jsonPath("$.approvalRequest.rejectReason").isEmpty());

        assertEquals(2, count("approval_requests"));
        assertEquals(2, count("notifications where kind = 'approval_request'"));
    }

    // ---- 권한 ----

    @Test
    @DisplayName("201: 재직 중 전임자(A′)도 요청한다")
    void activePredecessorRequests() throws Exception {
        jdbc.update("delete from handovers where id = ?", handover);
        handover = handover("active_predecessor");
        workItem(question(1, "담당 업무", true), "월말 정산", "member");

        request().andExpect(status().isCreated())
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("active_predecessor"));
    }

    @Test
    @DisplayName("직접 작성으로 전환하면 C만 요청하고 알림은 보내지 않는다")
    void onlySupervisorRequestsAfterDirectWrite() throws Exception {
        jdbc.update("update handovers set direct_write_at = now() where id = ?", handover);
        jdbc.update("update handover_access set ended_at = now(), end_reason = 'direct_write' where member_id = ?",
                id(writer));

        expect(request(), 404, "NOT_FOUND");
        send(login(supervisor), String.valueOf(handover), UUID.randomUUID())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("supervisor"));

        assertEquals(0, count("notifications"));
    }

    @Test
    @DisplayName("401·403·404: 지금 쓰는 사람만 요청한다")
    void rejectsOthers() throws Exception {
        String id = String.valueOf(handover);

        expect(send(null, id, UUID.randomUUID()), 401, "UNAUTHENTICATED");
        expect(send(login(supervisor), id, UUID.randomUUID()), 403, "FORBIDDEN");
        expect(send(login(successor), id, UUID.randomUUID()), 403, "FORBIDDEN");
        expect(send(login(member(writer.company)), id, UUID.randomUUID()), 404, "NOT_FOUND");
        expect(send(cookie, "abc", UUID.randomUUID()), 404, "NOT_FOUND");
        expect(send(cookie, String.valueOf(Long.MAX_VALUE), UUID.randomUUID()), 404, "NOT_FOUND");

        assertNotRequested();
    }

    // ---- 거부 ----

    @Test
    @DisplayName("409: 빈 필수 문항의 번호를 모두 알려준다")
    void rejectsEmptyRequiredItems() throws Exception {
        jdbc.update("update work_items set content = '  ' where id = ?", workItem);
        long missing = question(3, "연락처", true);

        ResultActions result = request();

        expect(result, 409, "REQUIRED_ITEMS_EMPTY");
        result.andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.errors[0].field").value(String.valueOf(requiredQuestion)))
                .andExpect(jsonPath("$.errors[0].reason").value("required"))
                .andExpect(jsonPath("$.errors[1].field").value(String.valueOf(missing)));
        assertNotRequested();
    }

    @Test
    @DisplayName("409: 자료 처리 중이면 거부하고, 실패한 자료가 있는 것은 괜찮다")
    void rejectsWhileProcessing() throws Exception {
        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        expect(request(), 409, "MATERIAL_PROCESSING");
        assertNotRequested();

        jdbc.update("update handovers set material_status = 'failed' where id = ?", handover);
        request().andExpect(status().isCreated());
    }

    @Test
    @DisplayName("409: 초안이 아직 없다")
    void rejectsBeforeDraft() throws Exception {
        jdbc.update("delete from work_items where handover_id = ?", handover);

        expect(request(), 409, "DRAFT_NOT_READY");
        assertNotRequested();
    }

    @Test
    @DisplayName("422: 요청 키가 없거나 형식이 틀리다")
    void rejectsInvalidKey() throws Exception {
        expect(send(cookie, String.valueOf(handover), null), 422, "VALIDATION_FAILED");
        expect(send(cookie, String.valueOf(handover), "abc"), 422, "VALIDATION_FAILED");
    }

    // ---- 반복과 동시 요청 ----

    @Test
    @DisplayName("같은 키로 다시 보내면 201과 처음 응답을 그대로 준다")
    void replaysSameKey() throws Exception {
        UUID key = UUID.randomUUID();
        String id = String.valueOf(handover);

        String first = body(send(cookie, id, key).andExpect(status().isCreated()));
        String second = body(send(cookie, id, key).andExpect(status().isCreated()));

        assertEquals(json.readTree(first), json.readTree(second));
        assertRequestedOnce();
    }

    @Test
    @DisplayName("200: 이미 요청 중이면 새로 만들지 않고 같은 요청본을 준다")
    void returnsPendingRequest() throws Exception {
        JsonNode first = json.readTree(body(request()));

        String second = body(request().andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value("already_done")));

        assertEquals(first.get("approvalRequest"), json.readTree(second).get("approvalRequest"));
        assertRequestedOnce();
    }

    @Test
    @DisplayName("동시에 두 번 눌러도 요청본과 알림은 하나다")
    void createsOnceWhenClickedTwice() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Integer> statuses = new ArrayList<>();

        try {
            Callable<Integer> click = () -> request().andReturn().getResponse().getStatus();
            for (Future<Integer> result : pool.invokeAll(List.of(click, click), 20, TimeUnit.SECONDS)) {
                statuses.add(result.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(List.of(200, 201), statuses.stream().sorted().toList());
        assertRequestedOnce();
    }

    @Test
    @DisplayName("작업본 저장이 먼저 끝나면 저장한 내용으로 요청본을 만든다")
    void copiesContentSavedFirst() throws Exception {
        requestWhileLocked(() -> jdbc.update("update work_items set content = '먼저 저장한 글' where id = ?", workItem))
                .andExpect(status().isCreated())
                .andExpect(jsonPath(item(0) + ".content").value("먼저 저장한 글"));
    }

    @Test
    @DisplayName("404: 직접 작성 전환이 먼저 끝나면 A의 요청을 저장하지 않는다")
    void directWriteSavedFirstWins() throws Exception {
        ResultActions late = requestWhileLocked(() -> {
            jdbc.update("update handovers set direct_write_at = now() where id = ?", handover);
            jdbc.update("update handover_access set ended_at = now(), end_reason = 'direct_write' where member_id = ?",
                    id(writer));
        });

        expect(late, 404, "NOT_FOUND");
        assertNotRequested();
    }

    // ---- 요청본 보기 (API-034) ----

    @Test
    @DisplayName("200: C가 열 때마다 검토 기록을 남긴다")
    void recordsReviewWheneverSupervisorOpens() throws Exception {
        String requestId = json.readTree(body(request())).at("/approvalRequest/id").asString();
        Cookie supervisorCookie = login(supervisor);

        view(supervisorCookie).andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").doesNotExist())
                .andExpect(jsonPath("$.approvalRequest.id").value(requestId))
                .andExpect(jsonPath("$.approvalRequest.requestNo").value(1))
                .andExpect(jsonPath("$.approvalRequest.status").value("requested"))
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("predecessor"))
                .andExpect(jsonPath("$.approvalRequest.requestedAt").value(endsWith("+09:00")))
                .andExpect(jsonPath(item(0) + ".content").value("월말 정산"))
                .andExpect(jsonPath(item(0) + ".sources[0].fileName").value("정산.txt"))
                .andExpect(jsonPath(item(0) + ".sources[0].chunkId").doesNotExist());
        assertEquals(1, count(reviewsOf(requestId)));

        view(supervisorCookie).andExpect(status().isOk());
        assertEquals(2, count(reviewsOf(requestId)));
        // 열어 봐도 건과 요청의 상태는 그대로다
        assertRequestedOnce();
    }

    @Test
    @DisplayName("200: 요청한 A가 열면 검토 기록을 남기지 않는다")
    void doesNotRecordWhenWriterOpens() throws Exception {
        request().andExpect(status().isCreated());

        view(cookie).andExpect(status().isOk()).andExpect(jsonPath(item(0) + ".content").value("월말 정산"));

        assertEquals(0, count("audit_logs"));
    }

    @Test
    @DisplayName("200: 재직 중 전임자(A′)도 자기 요청본을 본다")
    void activePredecessorViews() throws Exception {
        jdbc.update("delete from handovers where id = ?", handover);
        handover = handover("active_predecessor");
        workItem(question(1, "담당 업무", true), "월말 정산", "member");
        request().andExpect(status().isCreated());

        view(cookie).andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("active_predecessor"));

        assertEquals(0, count("audit_logs"));
    }

    @Test
    @DisplayName("200: 작업본이 바뀌어도 요청 당시 내용과 출처를 준다")
    void showsContentAsRequested() throws Exception {
        request().andExpect(status().isCreated());
        jdbc.update("update work_items set content = '나중에 바뀐 글' where id = ?", workItem);
        jdbc.update("delete from work_item_sources where work_item_id = ?", workItem);

        view(login(supervisor)).andExpect(status().isOk())
                .andExpect(jsonPath(item(0) + ".content").value("월말 정산"))
                .andExpect(jsonPath(item(0) + ".sources[0].location").value("첫 줄"));
    }

    @Test
    @DisplayName("200: 다시 요청하면 가장 최근 요청본을 준다")
    void showsLatestRequest() throws Exception {
        request().andExpect(status().isCreated());
        reject();
        request().andExpect(status().isCreated());

        view(login(supervisor)).andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalRequest.requestNo").value(2));
    }

    @Test
    @DisplayName("직접 작성으로 전환하면 C만 보고 A에게는 숨긴다")
    void onlySupervisorViewsAfterDirectWrite() throws Exception {
        jdbc.update("update handovers set direct_write_at = now() where id = ?", handover);
        jdbc.update("update handover_access set ended_at = now(), end_reason = 'direct_write' where member_id = ?",
                id(writer));
        Cookie supervisorCookie = login(supervisor);
        send(supervisorCookie, String.valueOf(handover), UUID.randomUUID()).andExpect(status().isCreated());

        expect(view(cookie), 404, "NOT_FOUND");
        view(supervisorCookie).andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalRequest.requestedByRole").value("supervisor"));

        assertEquals(1, count("audit_logs where action = 'reviewed'"));
    }

    @Test
    @DisplayName("401·404: 로그인하지 않았거나 볼 수 없는 사람에게는 건을 숨긴다")
    void hidesRequestFromOthers() throws Exception {
        // 승인 요청 전에도 B에게는 409가 아니라 404다
        expect(view(login(successor)), 404, "NOT_FOUND");
        request().andExpect(status().isCreated());

        expect(view(null), 401, "UNAUTHENTICATED");
        expect(view(login(successor)), 404, "NOT_FOUND");
        expect(view(login(member(writer.company))), 404, "NOT_FOUND");
        Member.Company otherCompany = companyRepository.save(new Member.Company("다른 회사"));
        expect(view(login(member(otherCompany))), 404, "NOT_FOUND");
        expect(view(cookie, "abc"), 404, "NOT_FOUND");
        expect(view(cookie, String.valueOf(Long.MAX_VALUE)), 404, "NOT_FOUND");

        assertEquals(0, count("audit_logs"));
    }

    @Test
    @DisplayName("409: 승인 요청 중이 아니면 검토 기록도 남기지 않는다")
    void rejectsViewWhenNotPending() throws Exception {
        Cookie supervisorCookie = login(supervisor);
        expect(view(supervisorCookie), 409, "ALREADY_CHANGED");

        request().andExpect(status().isCreated());
        reject();
        expect(view(supervisorCookie), 409, "ALREADY_CHANGED");

        jdbc.update("update handovers set status = 'approved' where id = ?", handover);
        expect(view(supervisorCookie), 409, "ALREADY_CHANGED");

        assertEquals(0, count("audit_logs where action = 'reviewed'"));
    }

    @Test
    @DisplayName("503: 검토 기록을 저장하지 못하면 요청본을 보여 주지 않는다")
    void hidesRequestWhenAuditFails() throws Exception {
        request().andExpect(status().isCreated());
        doThrow(new BusinessException(ErrorCode.AUDIT_WRITE_FAILED))
                .when(auditService).record(any(), any(), eq("reviewed"), any(), any(), any());

        ResultActions result = view(login(supervisor));

        expect(result, 503, "AUDIT_WRITE_FAILED");
        result.andExpect(jsonPath("$.approvalRequest").doesNotExist());
    }

    @Test
    @DisplayName("C가 본 요청본의 번호로 승인(API-036)할 수 있다")
    void viewedRequestCanBeApproved() throws Exception {
        doNothing().when(graph).prepare(any(), any(), any());
        doNothing().when(graph).publish(any(), any());
        doReturn(true).when(graph).rollbackPending(any(), any());
        request().andExpect(status().isCreated());
        Cookie supervisorCookie = login(supervisor);
        String requestId = json.readTree(body(view(supervisorCookie))).at("/approvalRequest/id").asString();

        mvc.perform(post("/api/v1/handovers/{id}/approval-requests/{requestId}/approve", handover, requestId)
                        .cookie(supervisorCookie).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handoverStatus").value("approved"));

        expect(view(supervisorCookie), 409, "ALREADY_CHANGED");
    }

    // ---- 요청과 확인 ----

    private ResultActions view(Cookie session) throws Exception {

        return view(session, String.valueOf(handover));
    }

    private ResultActions view(Cookie session, String handoverId) throws Exception {
        MockHttpServletRequestBuilder call = get("/api/v1/handovers/{id}/approval-requests/current", handoverId);
        if (session != null) call.cookie(session);

        return mvc.perform(call);
    }

    /* 반려 API(API-037)가 아직 없어 SQL로 반려한다 */
    private void reject() {
        jdbc.update("""
                update approval_requests set status = 'rejected', reject_reason = '보완', decided_by = ?,
                    decided_at = now()
                where handover_id = ?
                """, id(supervisor), handover);
        jdbc.update("update handovers set status = 'drafting' where id = ?", handover);
    }

    private String reviewsOf(String requestId) {

        return "audit_logs where action = 'reviewed' and target_type = 'approval_request' and target_id = " + requestId
                + " and actor_member_id = " + supervisor.id() + " and handover_id = " + handover;
    }

    private ResultActions request() throws Exception {

        return send(cookie, String.valueOf(handover), UUID.randomUUID());
    }

    private ResultActions send(Cookie session, String handoverId, Object key) throws Exception {
        MockHttpServletRequestBuilder call = post("/api/v1/handovers/{id}/approval-requests", handoverId);
        if (session != null) call.cookie(session);
        if (key != null) call.header("Idempotency-Key", key);

        return mvc.perform(call);
    }

    /* 다른 저장이 건을 잠근 동안 승인을 요청하고, 요청이 기다리는 것을 확인한 뒤 그 저장을 끝낸다 */
    private ResultActions requestWhileLocked(Runnable change) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            Future<ResultActions> late = transactions.execute(status -> {
                handoverRepository.lockHandover(handover);
                Integer backend = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                Future<ResultActions> pending = pool.submit(this::request);
                awaitBlockedBy(backend);
                change.run();
                return pending;
            });

            return late.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitBlockedBy(Integer backend) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject(
                    "select count(*) from pg_locks where not granted and ? = any(pg_blocking_pids(pid))",
                    Integer.class, backend);
            if (waiting > 0) return;

            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        fail("승인 요청이 건 잠금을 기다리지 않았다");
    }

    private void edit(String content) throws Exception {
        mvc.perform(put("/api/v1/handovers/{id}/work-items/{itemId}", handover, workItem).cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("content", content, "lockVersion", 0))))
                .andExpect(status().isOk());
    }

    private static void expect(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private static String body(ResultActions result) throws Exception {

        return result.andReturn().getResponse().getContentAsString();
    }

    private static String item(int index) {

        return "$.approvalRequest.content.sections[0].items[" + index + "]";
    }

    private JsonNode savedItem(int index) {
        String content = jdbc.queryForObject(
                "select content::text from approval_requests where handover_id = ?", String.class, handover);

        return json.readTree(content).at("/sections/0/items/" + index);
    }

    private void assertRequestedOnce() {
        assertEquals(1, count("handovers where status = 'approval_pending'"));
        assertEquals(1, count("approval_requests where status = 'requested' and request_no = 1"));
        assertEquals(1, count("approval_requests"));
        assertEquals(1, count("notifications"));
    }

    private void assertNotRequested() {
        assertEquals(1, count("handovers where status = 'drafting'"));
        assertEquals(0, count("approval_requests"));
        assertEquals(0, count("notifications"));
    }

    // ---- 테스트 데이터 ----

    /* 이번 테스트의 회사에 있는 행만 센다 */
    private int count(String tableAndCondition) {
        String sql = "select count(*) from " + tableAndCondition
                + (tableAndCondition.contains(" where ") ? " and" : " where") + " company_id = " + company;

        return jdbc.queryForObject(sql, Integer.class);
    }

    private long insert(String sql, Object... args) {

        return jdbc.queryForObject(sql, Long.class, args);
    }

    private static long id(Member member) {

        return Long.parseLong(member.id());
    }

    private Member member(Member.Company of) {

        return accountService.create("request-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {

        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long handover(String writerRole) {
        long id = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'completed') returning id
                """, company);
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role) values (?, ?, ?, 'supervisor')
                """, company, id, id(supervisor));
        join(id, writer, writerRole);
        join(id, successor, "successor");

        return id;
    }

    private void join(long handoverId, Member member, String role) {
        long invitation = insert("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, ?, ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?) returning id
                """, company, handoverId, role, member.email, UUID.randomUUID().toString(),
                id(supervisor), id(member));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, ?, ?)
                """, company, handoverId, id(member), role, invitation);
    }

    private long question(int order, String text, boolean required) {

        return insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', ?, ?, ?) returning id
                """, company, handover, order, text, required);
    }

    private long workItem(long questionId, String content, String sourceType) {

        return insert("""
                insert into work_items (company_id, handover_id, question_id, draft_content, content, source_type)
                values (?, ?, ?, ?, ?, ?) returning id
                """, company, handover, questionId, content, content, sourceType);
    }

    private long source(long workItemId) {
        long material = insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format, size_bytes,
                    content_hash, status, added_by, file_dated_at)
                values (?, ?, 'upload', '정산.txt', 'txt', 1, 'fixture', 'succeeded', ?, '2026-11-02T20:00:00Z')
                returning id
                """, company, handover, id(writer));
        long chunkId = insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 0, '월말 정산', '첫 줄') returning id
                """, company, handover, material);
        jdbc.update("""
                insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                values (?, ?, ?, ?, 'content')
                """, company, handover, workItemId, chunkId);

        return chunkId;
    }
}
