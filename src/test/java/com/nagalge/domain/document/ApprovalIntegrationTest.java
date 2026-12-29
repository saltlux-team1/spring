package com.nagalge.domain.document;

import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.service.GraphApprovalService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.*;

/* API-036 승인. 승인 요청(API-033)이 아직 없어 요청본은 SQL로 넣는다 */
@SpringBootTest
@AutoConfigureMockMvc
class ApprovalIntegrationTest {

    private static final String CONTENT = """
            {"sections": [{"name": "업무", "items": [
                {"questionId": "1", "text": "정산 주기", "content": "매월 말일", "sources": [
                    {"chunkId": "7003", "target": "content", "fileName": "단가표.xlsx", "location": "5행",
                     "fileDatedAt": "2026-11-02T20:00:00Z"}]},
                {"questionId": "2", "text": "거래처 단가", "content": "1,300원", "materialValue": "1,200원", "sources": [
                    {"chunkId": "7002", "target": "material_value", "fileName": "단가표.xlsx", "location": "2행"}]},
                {"questionId": "3", "text": "참고 사항", "content": ""}
            ]}], "qaPairs": []}
            """;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired HandoverRepository handovers;
    @Autowired TransactionTemplate transactions;
    @Autowired EntityManager entityManager;
    @MockitoSpyBean AuditService audit;
    @MockitoSpyBean GraphApprovalService graph;

    private long company, handover, request;
    private Member supervisor, writer, successor;
    private Cookie cookie;

    @BeforeEach
    void setup() throws Exception {
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        supervisor = member(saved);
        writer = member(saved);
        successor = member(saved);
        jdbc.update("update members set is_supervisor = true where id = ?", id(supervisor));
        cookie = login(supervisor);

        handover = handover(false);
        request = request(handover, 1, "requested", writer);

        // Neo4j 없이도 돌도록 그래프 저장은 흉내만 낸다
        doNothing().when(graph).prepare(any(), any(), any());
        doNothing().when(graph).publish(any(), any());
        doReturn(true).when(graph).rollbackPending(any(), any());
    }

    @Test
    void 승인하면_승인본을_저장하고_후임자에게_공개한다() throws Exception {
        approve(cookie, handover, request, UUID.randomUUID())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handoverStatus").value("approved"))
                .andExpect(jsonPath("$.documentVersionNo").value(1))
                .andExpect(jsonPath("$.firstApprovedAt").value(endsWith("+09:00")))
                .andExpect(jsonPath("$.selfApproved").value(false))
                .andExpect(jsonPath("$.notice").doesNotExist())
                .andExpect(jsonPath("$.handoverId").doesNotExist())
                .andExpect(jsonPath("$.package").doesNotExist());

        assertEquals(1, count("handover_documents d where version_no = 1 and graph_revision is not null"
                + " and content = (select content from approval_requests where id = d.approval_request_id)"
                + " and approval_request_id = " + request));
        assertEquals(1, count("approval_requests where status = 'approved' and decided_at is not null"
                + " and decided_by = " + supervisor.id()));
        assertEquals(1, count("handovers where status = 'approved' and first_approved_at is not null"
                + " and close_due_at > first_approved_at and id = " + handover));
        assertEquals(1, count("audit_logs where action = 'approved'"));
        assertEquals(0, count("audit_logs where action = 'self_approved'"));
        assertEquals(1, count("notifications where kind = 'published'"));
        assertEquals(1, count("notifications where kind = 'published' and member_id = " + successor.id()));
    }

    @Test
    void 승인한_내용과_출처를_그래프에_저장하고_공개한다() throws Exception {
        approve(cookie, handover, request, UUID.randomUUID()).andExpect(status().isOk());

        UUID revision = jdbc.queryForObject(
                "select graph_revision from handover_documents where handover_id = ?", UUID.class, handover);
        ArgumentCaptor<GraphApprovalSnapshot> saved = ArgumentCaptor.forClass(GraphApprovalSnapshot.class);
        InOrder order = inOrder(graph);
        // 승인본에 적힌 번호와 같은 그래프를 저장한 뒤 공개했는지 확인한다
        order.verify(graph).prepare(eq(scope()), eq(revision), saved.capture());
        order.verify(graph).publish(scope(), revision);

        // 비워 둔 3번 문항은 넣지 않고, 자료 근거가 없는 2번 내용은 작성자가 쓴 것으로 남긴다
        assertEquals(List.of(
                new Item("1", "정산 주기", "매월 말일", null, List.of(
                        new Citation(Target.CONTENT, Kind.MATERIAL, "7003", "단가표.xlsx", "5행", "2026-11-03"))),
                new Item("2", "거래처 단가", "1,300원", "1,200원", List.of(
                        new Citation(Target.CONTENT, Kind.AUTHOR, "2", null, null, null),
                        new Citation(Target.MATERIAL_VALUE, Kind.MATERIAL, "7002", "단가표.xlsx", "2행", null)))
        ), saved.getValue().items());
    }

    @Test
    void 그래프_반영_중에_철회가_들어오면_철회가_이긴다() throws Exception {
        // 그래프를 저장하는 순간에 철회가 저장된 상황을 만든다
        doAnswer(call -> {
            jdbc.update("update approval_requests set status = 'withdrawn' where id = ?", request);
            jdbc.update("update handovers set status = 'drafting' where id = ?", handover);

            return null;
        }).when(graph).prepare(any(), any(), any());

        expect(approve(cookie, handover, request, UUID.randomUUID()), 409, "ALREADY_CHANGED");

        assertEquals(1, count("handovers where status = 'drafting' and first_approved_at is null"));
        assertEquals(0, count("handover_documents"));
        assertEquals(0, count("notifications"));
        verify(graph, never()).publish(any(), any());
        verify(graph).rollbackPending(eq(scope()), any());
    }

    @Test
    void 그래프에_저장하지_못하면_승인하지_않는다() throws Exception {
        doThrow(new IllegalStateException("neo4j")).when(graph).prepare(any(), any(), any());

        expect(approve(cookie, handover, request, UUID.randomUUID()), 503, "GRAPH_UPDATE_FAILED");

        assertNotApproved();
    }

    @Test
    void 그래프를_공개하지_못하면_승인하지_않고_다시_시도할_수_있다() throws Exception {
        UUID key = UUID.randomUUID();
        // 첫 공개는 실패하고 두 번째는 성공한다
        doThrow(new IllegalStateException("neo4j")).doNothing().when(graph).publish(any(), any());

        expect(approve(cookie, handover, request, key), 503, "GRAPH_UPDATE_FAILED");
        assertNotApproved();
        verify(graph).rollbackPending(eq(scope()), any());

        approve(cookie, handover, request, key).andExpect(status().isOk());
        assertApprovedOnce();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
    void 승인하면_베타봇이_읽을_그래프가_공개된다() throws Exception {
        // 여기서만 실제 Neo4j에 저장한다
        doCallRealMethod().when(graph).prepare(any(), any(), any());
        doCallRealMethod().when(graph).publish(any(), any());
        doCallRealMethod().when(graph).rollbackPending(any(), any());

        approve(cookie, handover, request, UUID.randomUUID()).andExpect(status().isOk());

        UUID revision = jdbc.queryForObject(
                "select graph_revision from handover_documents where handover_id = ?", UUID.class, handover);
        List<Item> published = graph.findPublished(scope(), revision);
        assertEquals(List.of("매월 말일", "1,300원"), published.stream().map(Item::value).toList());
    }

    @Test
    void 같은_키로_다시_보내면_처음_응답을_준다() throws Exception {
        UUID key = UUID.randomUUID();

        String first = body(approve(cookie, handover, request, key).andExpect(status().isOk()));
        String second = body(approve(cookie, handover, request, key).andExpect(status().isOk()));

        assertEquals(json.readTree(first), json.readTree(second));
        assertApprovedOnce();
    }

    @Test
    void 이미_승인한_요청은_새로_만들지_않고_알린다() throws Exception {
        String first = body(approve(cookie, handover, request, UUID.randomUUID()).andExpect(status().isOk()));

        approve(cookie, handover, request, UUID.randomUUID())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value("already_done"))
                .andExpect(jsonPath("$.firstApprovedAt")
                        .value(json.readTree(first).at("/firstApprovedAt").asString()));

        assertApprovedOnce();
        verify(graph, times(1)).prepare(any(), any(), any());
    }

    @Test
    void 동시에_두_번_눌러도_한_번만_승인한다() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Callable<Integer> click = () ->
                    approve(cookie, handover, request, UUID.randomUUID()).andReturn().getResponse().getStatus();

            for (Future<Integer> result : pool.invokeAll(List.of(click, click), 20, TimeUnit.SECONDS))
                assertEquals(200, result.get());
        } finally {
            pool.shutdownNow();
        }

        assertApprovedOnce();
    }

    @Test
    void 철회가_먼저_저장되면_승인하지_않는다() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            // 철회가 건을 잠근 동안 승인을 누르고, 승인이 잠금을 기다리는 것을 확인한 뒤 철회를 저장한다
            Future<ResultActions> late = transactions.execute(status -> {
                handovers.lockHandover(handover);
                Integer me = jdbc.queryForObject("select pg_backend_pid()", Integer.class);

                Future<ResultActions> approval =
                        pool.submit(() -> approve(cookie, handover, request, UUID.randomUUID()));
                awaitBlockedBy(me);

                jdbc.update("update approval_requests set status = 'withdrawn' where id = ?", request);
                jdbc.update("update handovers set status = 'drafting' where id = ?", handover);

                return approval;
            });

            expect(late.get(20, TimeUnit.SECONDS), 409, "ALREADY_CHANGED");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, count("handovers where status = 'drafting' and first_approved_at is null"));
        assertEquals(0, count("handover_documents"));
        assertEquals(0, count("notifications"));
    }

    @Test
    void 반려하거나_철회한_요청은_승인할_수_없다() throws Exception {
        for (String decided : List.of("rejected", "withdrawn")) {
            long other = handover(false);
            long old = request(other, 1, decided, writer);
            request(other, 2, "requested", writer);

            expect(approve(cookie, other, old, UUID.randomUUID()), 409, "ALREADY_CHANGED");
        }

        assertEquals(0, count("handover_documents"));
    }

    @Test
    void 이_건의_상급자만_승인할_수_있다() throws Exception {
        expect(approve(null, handover, request, UUID.randomUUID()), 401, "UNAUTHENTICATED");
        expect(approve(login(writer), handover, request, UUID.randomUUID()), 403, "FORBIDDEN");
        expect(approve(login(successor), handover, request, UUID.randomUUID()), 403, "FORBIDDEN");

        // 같은 회사라도 다른 건의 상급자
        Member other = member(supervisor.company);
        jdbc.update("update members set is_supervisor = true where id = ?", id(other));
        expect(approve(login(other), handover, request, UUID.randomUUID()), 404, "NOT_FOUND");

        assertEquals(0, count("handover_documents"));
    }

    @Test
    void 없는_건이나_다른_건의_요청은_찾을_수_없다() throws Exception {
        long other = handover(false);
        long otherRequest = request(other, 1, "requested", writer);

        expect(approve(cookie, handover, otherRequest, UUID.randomUUID()), 404, "NOT_FOUND");
        expect(approve(cookie, Long.MAX_VALUE, request, UUID.randomUUID()), 404, "NOT_FOUND");
        expect(send(cookie, "abc", String.valueOf(request), UUID.randomUUID()), 404, "NOT_FOUND");
        expect(send(cookie, String.valueOf(handover), "abc", UUID.randomUUID()), 404, "NOT_FOUND");
    }

    @Test
    void 요청_키가_없으면_거부한다() throws Exception {
        expect(approve(cookie, handover, request, null), 422, "VALIDATION_FAILED");
    }

    @Test
    void 자기가_쓴_인수인계서는_직접_작성한_건만_승인한다() throws Exception {
        long normal = handover(false);
        long mine = request(normal, 1, "requested", supervisor);
        expect(approve(cookie, normal, mine, UUID.randomUUID()), 403, "SELF_APPROVAL_FORBIDDEN");
        assertEquals(0, count("handover_documents"));

        long direct = handover(true);
        long directRequest = request(direct, 1, "requested", supervisor);
        approve(cookie, direct, directRequest, UUID.randomUUID())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selfApproved").value(true));

        assertEquals(1, count("audit_logs where action = 'approved' and handover_id = " + direct));
        assertEquals(1, count("audit_logs where action = 'self_approved' and handover_id = " + direct));
    }

    @Test
    void 감사_기록을_남기지_못하면_승인도_저장하지_않는다() throws Exception {
        doThrow(new BusinessException(ErrorCode.AUDIT_WRITE_FAILED))
                .when(audit).record(any(), any(), eq("approved"), any(), any(), any());

        expect(approve(cookie, handover, request, UUID.randomUUID()), 503, "AUDIT_WRITE_FAILED");

        assertNotApproved();
    }

    // 평가 전용 건은 DB에 하나뿐이고 지울 수 없어 끝나면 되돌린다
    @Test
    @Transactional
    @DisplayName("평가 전용 건은 종료일과 삭제 예고 없이 승인하고 종료할 수 없다")
    void approvesEvaluationHandoverWithoutCloseDate() throws Exception {
        long evaluation = evaluationHandover();
        long evaluationRequest = request(evaluation, 1, "requested", supervisor);

        approve(cookie, evaluation, evaluationRequest, UUID.randomUUID())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handoverStatus").value("approved"));
        // 테스트가 트랜잭션 안에서 돌므로 DB 제약은 직접 반영해야 검사된다
        entityManager.flush();

        assertEquals(1, count("handovers where status = 'approved' and first_approved_at is not null"
                + " and close_due_at is null and id = " + evaluation));
        assertEquals(1, count("handover_documents where handover_id = " + evaluation));
        assertEquals(0, count("notifications where kind = 'deletion_notice'"));

        mvc.perform(get("/api/v1/handovers/{id}", evaluation).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handover.status").value("approved"))
                .andExpect(jsonPath("$.closeDeclaration").doesNotExist());
        expect(mvc.perform(post("/api/v1/handovers/{id}/close-declaration", evaluation).cookie(cookie)
                .header("Idempotency-Key", UUID.randomUUID())), 403, "FORBIDDEN");
    }

    // ---- 요청과 확인 ----

    private ResultActions approve(Cookie session, long handoverId, long requestId, UUID key) throws Exception {

        return send(session, String.valueOf(handoverId), String.valueOf(requestId), key);
    }

    private ResultActions send(Cookie session, String handoverId, String requestId, UUID key) throws Exception {
        MockHttpServletRequestBuilder call =
                post("/api/v1/handovers/{handoverId}/approval-requests/{requestId}/approve", handoverId, requestId);
        if (session != null) call.cookie(session);
        if (key != null) call.header("Idempotency-Key", key);

        return mvc.perform(call);
    }

    private static void expect(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private static String body(ResultActions result) throws Exception {

        return result.andReturn().getResponse().getContentAsString();
    }

    private void assertApprovedOnce() {
        assertEquals(1, count("handover_documents"));
        assertEquals(1, count("audit_logs where action = 'approved'"));
        assertEquals(1, count("notifications where kind = 'published'"));
    }

    private void assertNotApproved() {
        assertEquals(1, count("handovers where status = 'approval_pending' and first_approved_at is null"));
        assertEquals(1, count("approval_requests where status = 'requested' and decided_at is null"));
        assertEquals(0, count("handover_documents"));
        assertEquals(0, count("notifications"));
    }

    private Scope scope() {

        return new Scope(String.valueOf(company), String.valueOf(handover));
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

    // ---- 테스트 데이터 ----

    /* 이번 테스트의 회사에 있는 행만 센다 */
    private int count(String tableAndCondition) {
        String sql = "select count(*) from " + tableAndCondition
                + (tableAndCondition.contains(" where ") ? " and" : " where") + " company_id = " + company;

        return jdbc.queryForObject(sql, Integer.class);
    }

    private static long id(Member member) {

        return Long.parseLong(member.id());
    }

    private Member member(Member.Company of) {

        return accounts.create("approval-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {

        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    /* 승인 요청 중인 건. direct 면 상급자가 직접 작성으로 전환해 작성자 권한이 끝난 상태 */
    private long handover(boolean direct) {
        long id = jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, direct_write_at)
                values (?, gen_random_uuid(), 'approval_pending', 'ready', case when ? then now() end) returning id
                """, Long.class, company, direct);
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role) values (?, ?, ?, 'supervisor')",
                company, id, id(supervisor));

        if (!direct) join(id, writer, "predecessor");
        join(id, successor, "successor");

        return id;
    }

    /* 상급자가 직접 작성한 평가 전용 건. 다른 테스트가 만든 건이 있으면 그 건과 회사를 쓴다 */
    private long evaluationHandover() throws Exception {
        List<Long> found = jdbc.queryForList("select id from handovers where is_evaluation", Long.class);
        long id = found.isEmpty()
                ? jdbc.queryForObject("""
                        insert into handovers (company_id, request_key, status, material_status, is_evaluation)
                        values (?, gen_random_uuid(), 'drafting', 'collecting', true) returning id
                        """, Long.class, company)
                : found.getFirst();
        company = jdbc.queryForObject("select company_id from handovers where id = ?", Long.class, id);
        supervisor = member(companies.findById(company).orElseThrow());
        entityManager.flush();

        jdbc.update("update members set is_supervisor = true where id = ?", id(supervisor));
        jdbc.update("""
                update handovers set status = 'approval_pending', material_status = 'completed', direct_write_at = now()
                where id = ?
                """, id);
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role) values (?, ?, ?, 'supervisor')",
                company, id, id(supervisor));
        // 위에서 SQL로 바꾼 값을 다시 읽게 한다
        entityManager.clear();
        cookie = login(supervisor);

        return id;
    }

    private void join(long handoverId, Member member, String role) {
        long invitation = jdbc.queryForObject("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, ?, ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?) returning id
                """, Long.class, company, handoverId, role, member.email, UUID.randomUUID().toString(),
                id(supervisor), id(member));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, ?, ?)
                """, company, handoverId, id(member), role, invitation);
    }

    private long request(long handoverId, int no, String status, Member requester) {

        return jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                values (?, ?, ?, ?::jsonb, ?, ?) returning id
                """, Long.class, company, handoverId, no, CONTENT, status, id(requester));
    }
}
