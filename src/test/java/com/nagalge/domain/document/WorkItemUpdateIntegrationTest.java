package com.nagalge.domain.document;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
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
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.*;

/* API-030 작업본 항목 고치기. 실제 요청과 테스트 DB로 확인한다. 초안(JOB-06)은 SQL로 넣는다 */
@SpringBootTest
@AutoConfigureMockMvc
class WorkItemUpdateIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired HandoverRepository handovers;
    @Autowired TransactionTemplate transactions;
    @MockitoSpyBean AuditService audit;

    private long company, handover, item;
    private Member supervisor, writer;
    private Cookie cookie;

    /* 작성 중인 건에 AI가 자료로 채운 항목 하나(버전 4)와 답 대기 질문 하나가 있는 상태 */
    @BeforeEach
    void setup() throws Exception {
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        supervisor = member(saved);
        writer = member(saved);
        jdbc.update("update members set is_supervisor = true where id = ?", id(supervisor));
        cookie = login(writer);

        handover = handover();
        item = item(handover);
    }

    /* 감사 기록은 1년 동안 지울 수 없어서, 기록이 가리키는 회원과 회사도 남긴다 */
    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id = ?", company);
    }

    // ---- 저장 ----

    @Test
    void 고치면_글과_질문과_감사_기록을_함께_저장한다() throws Exception {
        update("월말 정산과 거래처 대금 지급", 4)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workItem.workItemId").value(String.valueOf(item)))
                .andExpect(jsonPath("$.workItem.text").value("담당 업무"))
                .andExpect(jsonPath("$.workItem.content").value("월말 정산과 거래처 대금 지급"))
                .andExpect(jsonPath("$.workItem.sourceType").value("member"))
                .andExpect(jsonPath("$.workItem.materialValue").value("월말 정산"))
                .andExpect(jsonPath("$.workItem.sources[0].fileName").value("정산.txt"))
                .andExpect(jsonPath("$.workItem.lockVersion").value(5))
                .andExpect(jsonPath("$.notice").doesNotExist());

        assertEquals(1, count("work_items where content = '월말 정산과 거래처 대금 지급' and source_type = 'member'"
                + " and draft_content = '월말 정산' and material_value = '월말 정산' and lock_version = 5"
                + " and updated_by = " + writer.id()));
        assertEquals(1, count("followup_questions where status = 'answered' and answered_at is not null"
                + " and answer is null and answered_by = " + writer.id()));
        assertEquals(1, count("audit_logs where action = 'edited' and target_type = 'work_item'"
                + " and target_id = " + item + " and handover_id = " + handover
                + " and actor_member_id = " + writer.id()));

        // 작업본 보기(API-029)에서도 고친 내용이 보인다
        mvc.perform(get("/api/v1/handovers/{id}/work-document", handover).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sections[0].items[0].content").value("월말 정산과 거래처 대금 지급"))
                .andExpect(jsonPath("$.sections[0].items[0].lockVersion").value(5));
    }

    @Test
    void 글을_비우면_출처를_지우고_질문은_그대로_둔다() throws Exception {
        update("", 4)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workItem.content").value(""))
                .andExpect(jsonPath("$.workItem.sourceType").isEmpty())
                .andExpect(jsonPath("$.workItem.materialValue").isEmpty())
                .andExpect(jsonPath("$.workItem.sources").isEmpty())
                .andExpect(jsonPath("$.workItem.lockVersion").value(5));

        assertEquals(1, count("work_items where content = '' and source_type is null and material_value is null"));
        assertEquals(0, count("work_item_sources"));
        assertEquals(1, count("chunks"));
        assertEquals(1, count("followup_questions where status = 'waiting' and answered_by is null"));
        assertEquals(1, count("audit_logs where action = 'edited'"));
        assertEquals(0, count("jobs"));     // 보완질문 AI(JOB-07)를 바로 돌리지 않는다
    }

    @Test
    void 같은_저장이_두_번_오면_한_번만_남는다() throws Exception {
        update("고친 글", 4).andExpect(status().isOk());

        update("고친 글", 4)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value("already_done"))
                .andExpect(jsonPath("$.workItem.lockVersion").value(5));

        assertEquals(1, count("work_items where lock_version = 5"));
        assertEquals(1, count("audit_logs where action = 'edited'"));
    }

    @Test
    void 직접_작성으로_전환하면_상급자만_고친다() throws Exception {
        expect(send(login(supervisor), handover, item, body("C가 쓴 글", 4)), 403, "FORBIDDEN");

        jdbc.update("update handovers set direct_write_at = now() where id = ?", handover);

        expect(update("A가 쓴 글", 4), 404, "NOT_FOUND");
        send(login(supervisor), handover, item, body("C가 쓴 글", 4))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workItem.sourceType").value("member"));

        assertEquals(1, count("work_items where content = 'C가 쓴 글' and updated_by = " + supervisor.id()));
    }

    /* 역할 이름이 DB에 저장되는 값과 다르면 A′가 404를 받는다 */
    @Test
    void 재직_중_전임자도_작업본을_보고_고친다() throws Exception {
        long activeHandover = handover("active_predecessor");
        long activeItem = item(activeHandover);

        mvc.perform(get("/api/v1/handovers/{id}/work-document", activeHandover).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sections[0].items[0].workItemId").value(String.valueOf(activeItem)))
                .andExpect(jsonPath("$.sections[0].items[0].content").value("월말 정산"));

        send(cookie, activeHandover, activeItem, body("A′가 고친 글", 4))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workItem.content").value("A′가 고친 글"))
                .andExpect(jsonPath("$.workItem.lockVersion").value(5));

        assertEquals(1, count("work_items where id = " + activeItem + " and content = 'A′가 고친 글'"
                + " and source_type = 'member' and lock_version = 5 and updated_by = " + writer.id()));
    }

    // ---- 거부 ----

    @Test
    void 입력이_잘못되면_422를_준다() throws Exception {
        expectInvalid(body("가".repeat(2001), 4), "content", "invalid_length");
        expectInvalid("{\"lockVersion\": 4}", "content", "required");
        expectInvalid("{\"content\": \"고친 글\"}", "lockVersion", "required");
        expectInvalid(body("고친 글", -1), "lockVersion", "out_of_range");
        assertUnchanged();

        update("가".repeat(2000), 4).andExpect(status().isOk());
    }

    @Test
    void 로그인하지_않았거나_다른_건의_항목이면_거부한다() throws Exception {
        expect(send(null, handover, item, body("고친 글", 4)), 401, "UNAUTHENTICATED");

        long other = handover();
        long otherItem = item(other);
        expect(send(cookie, handover, otherItem, body("고친 글", 4)), 404, "NOT_FOUND");
        assertEquals(0, count("work_items where lock_version <> 4"));

        long empty = handover();
        expect(send(cookie, empty, item, body("고친 글", 4)), 409, "DRAFT_NOT_READY");
    }

    @Test
    void 감사_기록을_남기지_못하면_글도_저장하지_않는다() throws Exception {
        doThrow(new BusinessException(ErrorCode.AUDIT_WRITE_FAILED))
                .when(audit).record(any(), any(), eq("edited"), any(), any(), any());

        expect(update("고친 글", 4), 503, "AUDIT_WRITE_FAILED");
        assertUnchanged();

        // 출처를 지운 뒤 실패해도 출처가 돌아온다
        expect(update("", 4), 503, "AUDIT_WRITE_FAILED");
        assertUnchanged();
    }

    // ---- 동시 저장 ----

    @Test
    void 두_창에서_동시에_저장하면_먼저_저장한_글만_남는다() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Map<Integer, String> textByStatus = new HashMap<>();

        try {
            List<String> texts = List.of("첫 번째 창", "두 번째 창");
            List<Callable<ResultActions>> saves = texts.stream()
                    .map(text -> (Callable<ResultActions>) () -> update(text, 4)).toList();
            List<Future<ResultActions>> results = pool.invokeAll(saves, 20, TimeUnit.SECONDS);

            for (int i = 0; i < texts.size(); i++) {
                ResultActions result = results.get(i).get();
                int code = result.andReturn().getResponse().getStatus();
                if (code != 200) expect(result, 409, "STALE_VERSION");
                textByStatus.put(code, texts.get(i));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Set.of(200, 409), textByStatus.keySet());
        assertEquals(textByStatus.get(200),
                jdbc.queryForObject("select content from work_items where id = ?", String.class, item));
        assertEquals(1, count("work_items where lock_version = 5"));
        assertEquals(1, count("audit_logs where action = 'edited'"));
    }

    @Test
    void 승인_요청이_먼저_저장되면_고치지_않는다() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();

        try {
            // 승인 요청이 건을 잠근 동안 저장을 누르고, 저장이 잠금을 기다리는 것을 확인한 뒤 승인 요청을 저장한다
            Future<ResultActions> late = transactions.execute(status -> {
                handovers.lockHandover(handover);
                Integer me = jdbc.queryForObject("select pg_backend_pid()", Integer.class);

                Future<ResultActions> save = pool.submit(() -> update("늦은 글", 4));
                awaitBlockedBy(me);

                jdbc.update("update handovers set status = 'approval_pending' where id = ?", handover);
                return save;
            });

            expect(late.get(20, TimeUnit.SECONDS), 409, "APPROVAL_PENDING");
        } finally {
            pool.shutdownNow();
        }

        assertUnchanged();
    }

    // ---- 요청과 확인 ----

    private ResultActions update(String content, int lockVersion) throws Exception {
        return send(cookie, handover, item, body(content, lockVersion));
    }

    private ResultActions send(Cookie session, long handoverId, long itemId, String body) throws Exception {
        MockHttpServletRequestBuilder call = put("/api/v1/handovers/{handoverId}/work-items/{itemId}", handoverId, itemId)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        if (session != null) call.cookie(session);
        return mvc.perform(call);
    }

    private String body(String content, int lockVersion) {
        return json.writeValueAsString(Map.of("content", content, "lockVersion", lockVersion));
    }

    private static void expect(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private void expectInvalid(String body, String field, String reason) throws Exception {
        ResultActions result = send(cookie, handover, item, body);
        expect(result, 422, "VALIDATION_FAILED");
        result.andExpect(jsonPath("$.errors[0].field").value(field))
                .andExpect(jsonPath("$.errors[0].reason").value(reason));
    }

    private void assertUnchanged() {
        assertEquals(1, count("work_items where content = '월말 정산' and source_type = 'material'"
                + " and material_value is null and lock_version = 4 and updated_by is null"));
        assertEquals(1, count("work_item_sources"));
        assertEquals(1, count("followup_questions where status = 'waiting'"));
        assertEquals(0, count("audit_logs where action = 'edited'"));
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

        fail("저장이 건 잠금을 기다리지 않았다");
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
        return accounts.create("work-item-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long handover() {
        return handover("predecessor");
    }

    private long handover(String writerRole) {
        long id = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'processed') returning id
                """, company);
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role) values (?, ?, ?, 'supervisor')",
                company, id, id(supervisor));

        long invitation = insert("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, ?, ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?)
                returning id
                """, company, id, writerRole, writer.email, UUID.randomUUID().toString(), id(supervisor), id(writer));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, ?, ?)
                """, company, id, id(writer), writerRole, invitation);
        return id;
    }

    private long item(long handoverId) {
        long material = insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format,
                                                size_bytes, content_hash, status, added_by)
                values (?, ?, 'upload', '정산.txt', 'txt', 1, 'fixture', 'succeeded', ?) returning id
                """, company, handoverId, id(writer));
        long chunk = insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 0, '월말 정산', '첫 줄') returning id
                """, company, handoverId, material);
        long question = insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', 1, '담당 업무', true) returning id
                """, company, handoverId);
        long id = insert("""
                insert into work_items (company_id, handover_id, question_id, draft_content, content,
                                        source_type, lock_version)
                values (?, ?, ?, '월말 정산', '월말 정산', 'material', 4) returning id
                """, company, handoverId, question);
        jdbc.update("""
                insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                values (?, ?, ?, ?, 'content')
                """, company, handoverId, id, chunk);
        jdbc.update("""
                insert into followup_questions (company_id, handover_id, question_id, question_text, "trigger", status)
                values (?, ?, ?, '지급일은 언제인가요?', 'rejection', 'waiting')
                """, company, handoverId, question);
        return id;
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
