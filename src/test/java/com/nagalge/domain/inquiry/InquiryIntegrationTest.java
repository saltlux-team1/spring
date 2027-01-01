package com.nagalge.domain.inquiry;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/* API-048 문의함과 문의 현황. 문의 보내기(API-047)가 아직 없어 문의는 SQL로 넣는다 */
@SpringBootTest
@AutoConfigureMockMvc
class InquiryIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accountService;
    @Autowired CompanyRepository companyRepository;

    private Member.Company company;
    private Member supervisor;
    private Member writer;
    private Member successor;

    @BeforeEach
    void setup() {
        company = companyRepository.save(new Member.Company("회사"));
        supervisor = createMember(company);
        writer = createMember(company);
        successor = createMember(company);
        jdbc.update("update members set is_supervisor = true where id = ?", toId(supervisor));
    }

    @Test
    @DisplayName("200: C는 이 건의 문의 전체를 최신순으로 보고, B는 본인이 보낸 문의만 본다")
    void listsByRole() throws Exception {
        long handover = createHandover("approved", false);
        long old = addInquiry(handover, successor, "answered", "경리팀이에요.", "2026-12-21 10:00+09");
        long recent = addInquiry(handover, successor, "waiting", null, "2026-12-22 10:00+09");
        // 이 건에서 다른 사람이 보낸 문의. B가 바뀐 경우처럼 본인 것만 걸러지는지 본다
        long others = addInquiry(handover, createMember(company), "waiting", null, "2026-12-23 10:00+09");

        listInquiries(supervisor, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waitingCount").value(2))
                .andExpect(jsonPath("$.answeredCount").value(1))
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].id").value(String.valueOf(others)))
                .andExpect(jsonPath("$.items[1].id").value(String.valueOf(recent)))
                .andExpect(jsonPath("$.items[2].id").value(String.valueOf(old)));

        listInquiries(successor, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waitingCount").value(1))
                .andExpect(jsonPath("$.answeredCount").value(1))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(String.valueOf(recent)))
                .andExpect(jsonPath("$.items[0].status").value("waiting"))
                .andExpect(jsonPath("$.items[0].messageId").isString())
                .andExpect(jsonPath("$.items[0].content").value("누구에게 요청하나요?"))
                .andExpect(jsonPath("$.items[0].sentAt").value("2026-12-22T10:00:00+09:00"))
                .andExpect(jsonPath("$.items[0].answer").value(nullValue()))
                .andExpect(jsonPath("$.items[0].answeredAt").value(nullValue()))
                .andExpect(jsonPath("$.items[1].status").value("answered"))
                .andExpect(jsonPath("$.items[1].answer").value("경리팀이에요."))
                .andExpect(jsonPath("$.items[1].answeredAt").value("2026-12-21T10:00:00+09:00"));
    }

    @Test
    @DisplayName("200: 그래프 반영 중이라 답 대기면, 저장된 답이 있어도 보여 주지 않는다")
    void hidesAnswerWhileWaiting() throws Exception {
        long handover = createHandover("approved", false);
        addInquiry(handover, successor, "waiting", "아직 반영하지 못한 답", "2026-12-21 10:00+09");

        for (Member viewer : List.of(supervisor, successor)) {
            listInquiries(viewer, handover)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.waitingCount").value(1))
                    .andExpect(jsonPath("$.items[0].answer").value(nullValue()))
                    .andExpect(jsonPath("$.items[0].answeredAt").value(nullValue()));
        }
    }

    @Test
    @DisplayName("200: 문의가 없으면 빈 목록이고, 다른 건의 문의는 섞이지 않는다")
    void returnsEmptyList() throws Exception {
        long handover = createHandover("approved", false);
        long other = createHandover("approved", false);
        addInquiry(other, successor, "waiting", null, "2026-12-21 10:00+09");

        for (Member viewer : List.of(supervisor, successor)) {
            expectEmpty(listInquiries(viewer, handover));
        }
    }

    @Test
    @DisplayName("공개 전이면 C는 빈 목록, B는 409")
    void separatesRolesBeforePublished() throws Exception {
        long handover = createHandover("approval_pending", false);

        expectEmpty(listInquiries(supervisor, handover));
        expectError(listInquiries(successor, handover), 409, "NOT_PUBLISHED");
    }

    @Test
    @DisplayName("403: A는 공개 전후 모두 볼 수 없다")
    void rejectsWriter() throws Exception {
        expectError(listInquiries(writer, createHandover("approved", false)), 403, "FORBIDDEN");
        expectError(listInquiries(writer, createHandover("approval_pending", false)), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("404: 다른 건의 C, 다른 회사 사람, 직접 작성 전환으로 접근을 잃은 A")
    void hidesFromOutsiders() throws Exception {
        long handover = createHandover("approved", true);
        Member otherSupervisor = createMember(company);
        jdbc.update("update members set is_supervisor = true where id = ?", toId(otherSupervisor));
        Member otherCompany = createMember(companyRepository.save(new Member.Company("다른 회사")));

        for (Member outsider : List.of(otherSupervisor, otherCompany, writer)) {
            expectError(listInquiries(outsider, handover), 404, "NOT_FOUND");
        }
    }

    @Test
    @DisplayName("404: 종료 기한이 지났거나 종료된 건, 없는 건, 틀린 ID")
    void hidesClosedOrMissing() throws Exception {
        long overdue = createHandover("approved", false);
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", overdue);
        expectError(listInquiries(supervisor, overdue), 404, "NOT_FOUND");

        long closed = createHandover("approved", false);
        jdbc.update("update handovers set status = 'closed' where id = ?", closed);
        expectError(listInquiries(supervisor, closed), 404, "NOT_FOUND");

        expectError(listInquiries(supervisor, Long.MAX_VALUE), 404, "NOT_FOUND");
        expectError(send(login(supervisor), "abc"), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("401: 로그인하지 않음")
    void rejectsAnonymous() throws Exception {
        expectError(send(null, String.valueOf(createHandover("approved", false))), 401, "UNAUTHENTICATED");
    }

    // ---- 요청과 확인 ----

    private ResultActions listInquiries(Member member, long handoverId) throws Exception {

        return send(login(member), String.valueOf(handoverId));
    }

    private ResultActions send(Cookie session, String handoverId) throws Exception {
        MockHttpServletRequestBuilder call = get("/api/v1/handovers/{handoverId}/inquiries", handoverId);
        if (session != null) call.cookie(session);

        return mvc.perform(call);
    }

    private static void expectError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private static void expectEmpty(ResultActions result) throws Exception {
        result.andExpect(status().isOk())
                .andExpect(jsonPath("$.waitingCount").value(0))
                .andExpect(jsonPath("$.answeredCount").value(0))
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    // ---- 테스트 데이터 ----

    private static long toId(Member member) {

        return Long.parseLong(member.id());
    }

    private Member createMember(Member.Company of) {

        return accountService.create("inquiry-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {

        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    /* direct 면 상급자가 직접 작성으로 전환해 작성자 권한이 끝난 상태 */
    private long createHandover(String status, boolean direct) {
        boolean approved = status.equals("approved");
        long id = jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, direct_write_at,
                    first_approved_at, close_due_at)
                values (?, gen_random_uuid(), ?, 'completed', case when ? then now() end,
                    case when ? then timestamptz '2026-12-20 10:00+09' end,
                    case when ? then timestamptz '2099-01-20 10:00+09' end) returning id
                """, Long.class, Long.parseLong(company.id()), status, direct, approved, approved);

        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role)
                values (?, ?, ?, 'supervisor')
                """, Long.parseLong(company.id()), id, toId(supervisor));
        join(id, writer, "predecessor");
        join(id, successor, "successor");
        if (approved) addDocument(id);

        if (direct) {
            jdbc.update("""
                    update handover_access set ended_at = now(), end_reason = 'direct_write'
                     where handover_id = ? and member_id = ?
                    """, id, toId(writer));
        }

        return id;
    }

    /* 베타봇 대화는 승인본이 있어야 저장할 수 있다 */
    private void addDocument(long handoverId) {
        jdbc.update("""
                with request as (
                    insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                    values (?, ?, 1, '{}', 'approved', ?) returning *)
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                select company_id, handover_id, 1, id, content from request
                """, Long.parseLong(company.id()), handoverId, toId(writer));
    }

    private void join(long handoverId, Member member, String role) {
        long invitation = jdbc.queryForObject("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, ?, ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?) returning id
                """, Long.class, Long.parseLong(company.id()), handoverId, role, member.email,
                UUID.randomUUID().toString(), toId(supervisor), toId(member));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, ?, ?)
                """, Long.parseLong(company.id()), handoverId, toId(member), role, invitation);
    }

    /* '모름' 답 하나와 거기서 보낸 문의. 답이 있으면 답한 시각은 보낸 시각과 같게 둔다 */
    private long addInquiry(long handoverId, Member sender, String status, String answer, String sentAt) {
        long message = jdbc.queryForObject("""
                insert into betabot_messages (company_id, handover_id, member_id, document_id, client_question_id,
                    question, result)
                select company_id, handover_id, ?, id, gen_random_uuid(), '재발행은 누구에게 요청하나요?', 'unknown'
                  from handover_documents where handover_id = ? returning id
                """, Long.class, toId(sender), handoverId);
        Long answeredBy = answer == null ? null : toId(supervisor);

        return jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status, sent_at,
                    answer, answered_by, answered_at)
                values (?, ?, ?, ?, '누구에게 요청하나요?', ?, ?::timestamptz,
                    ?, ?, case when ? then ?::timestamptz end) returning id
                """, Long.class, Long.parseLong(company.id()), handoverId, message, toId(sender), status, sentAt,
                answer, answeredBy, answer != null, sentAt);
    }
}
