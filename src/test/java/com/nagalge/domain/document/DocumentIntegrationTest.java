package com.nagalge.domain.document;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

/* API-039 최신 승인본 보기. 승인과 문의 답변을 거치지 않고 승인본을 SQL로 넣는다 */
@SpringBootTest
@AutoConfigureMockMvc
class DocumentIntegrationTest {

    private static final String CONTENT = """
            {"sections": [{"name": "업무 개요", "items": [
                {"questionId": "1", "text": "정산 주기", "required": true, "content": "%s", "sourceType": "material",
                 "materialValue": null, "sources": [
                    {"chunkId": "7003", "target": "content", "fileName": "단가표.xlsx", "location": "5행",
                     "fileDatedAt": "2026-11-02T20:00:00Z"}]},
                {"questionId": "2", "text": "거래처 단가", "required": true, "content": "1,300원", "sourceType": "member",
                 "materialValue": "1,200원", "sources": []},
                {"questionId": "3", "text": "참고 사항", "required": false, "content": "", "sourceType": null,
                 "materialValue": null, "sources": []}
            ]}], "qaPairs": []}
            """;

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
    @DisplayName("200: 승인본 내용을 명세 모양으로 주고 출처와 자료 값은 내보내지 않는다")
    void returnsDocument() throws Exception {
        long handover = createPublished(false);

        getDocument(successor, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versionNo").value(1))
                .andExpect(jsonPath("$.firstApprovedAt").value("2026-12-20T10:00:00+09:00"))
                .andExpect(jsonPath("$.selfApproved").value(false))
                .andExpect(jsonPath("$.closeDueAt").value("2099-01-20T10:00:00+09:00"))
                .andExpect(jsonPath("$.content.sections[0].name").value("업무 개요"))
                .andExpect(jsonPath("$.content.sections[0].items[0].questionId").value("1"))
                .andExpect(jsonPath("$.content.sections[0].items[0].text").value("정산 주기"))
                .andExpect(jsonPath("$.content.sections[0].items[0].required").value(true))
                .andExpect(jsonPath("$.content.sections[0].items[0].content").value("매월 말일"))
                .andExpect(jsonPath("$.content.sections[0].items[0].sourceType").value("material"))
                .andExpect(jsonPath("$.content.sections[0].items[0].differsFromMaterial").value(false))
                .andExpect(jsonPath("$.content.sections[0].items[1].differsFromMaterial").value(true))
                .andExpect(jsonPath("$.content.sections[0].items[2].content").value(""))
                .andExpect(jsonPath("$.content.qaPairs").isEmpty())
                .andExpect(content().string(not(containsString("sources"))))
                .andExpect(content().string(not(containsString("chunkId"))))
                .andExpect(content().string(not(containsString("1,200원"))));
    }

    @Test
    @DisplayName("200: 이 건의 A·B·C가 모두 보고 감사 기록은 남지 않는다")
    void allowsEveryRole() throws Exception {
        long handover = createPublished(false);

        for (Member viewer : List.of(supervisor, writer, successor)) {
            getDocument(viewer, handover).andExpect(status().isOk());
        }

        Integer auditCount = jdbc.queryForObject(
                "select count(*) from audit_logs where handover_id = ?", Integer.class, handover);
        assertEquals(0, auditCount);
    }

    @Test
    @DisplayName("200: 새 버전이 있으면 최신 버전을 주고 최초 승인일은 그대로다")
    void returnsLatestVersion() throws Exception {
        long handover = createPublished(false);
        addSecondVersion(handover);

        getDocument(successor, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versionNo").value(2))
                .andExpect(jsonPath("$.firstApprovedAt").value("2026-12-20T10:00:00+09:00"))
                .andExpect(jsonPath("$.content.sections[0].items[0].content").value("매월 25일"));
    }

    @Test
    @DisplayName("직접 작성한 건은 selfApproved가 true이고, 접근을 잃은 A는 404")
    void hidesFromWriterAfterDirectWrite() throws Exception {
        long handover = createPublished(true);

        getDocument(successor, handover)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selfApproved").value(true));
        expectError(getDocument(writer, handover), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("409: 공개 전이면 역할과 관계없이 볼 수 없다")
    void rejectsBeforePublished() throws Exception {
        long handover = createHandover("approval_pending", false);

        for (Member viewer : List.of(supervisor, writer, successor)) {
            expectError(getDocument(viewer, handover), 409, "NOT_PUBLISHED");
        }
    }

    @Test
    @DisplayName("404: 공개 전이라도 이 건의 사람이 아니면 건이 있는지 알리지 않는다")
    void hidesFromOutsiders() throws Exception {
        long published = createPublished(false);
        long pending = createHandover("approval_pending", false);
        Member sameCompany = createMember(company);
        Member otherCompany = createMember(companyRepository.save(new Member.Company("다른 회사")));

        for (Member outsider : List.of(sameCompany, otherCompany)) {
            expectError(getDocument(outsider, published), 404, "NOT_FOUND");
            expectError(getDocument(outsider, pending), 404, "NOT_FOUND");
        }
    }

    @Test
    @DisplayName("404: 종료 기한이 지났거나 종료된 건, 없는 건, 틀린 ID")
    void hidesClosedOrMissing() throws Exception {
        long overdue = createPublished(false);
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", overdue);
        expectError(getDocument(successor, overdue), 404, "NOT_FOUND");

        long closed = createPublished(false);
        jdbc.update("update handovers set status = 'closed' where id = ?", closed);
        expectError(getDocument(successor, closed), 404, "NOT_FOUND");

        expectError(getDocument(successor, Long.MAX_VALUE), 404, "NOT_FOUND");
        expectError(send(login(successor), "abc"), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("401: 로그인하지 않음")
    void rejectsAnonymous() throws Exception {
        expectError(send(null, String.valueOf(createPublished(false))), 401, "UNAUTHENTICATED");
    }

    // ---- 요청과 확인 ----

    private ResultActions getDocument(Member member, long handoverId) throws Exception {

        return send(login(member), String.valueOf(handoverId));
    }

    private ResultActions send(Cookie session, String handoverId) throws Exception {
        MockHttpServletRequestBuilder call = get("/api/v1/handovers/{handoverId}/document", handoverId);
        if (session != null) call.cookie(session);

        return mvc.perform(call);
    }

    private static void expectError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    // ---- 테스트 데이터 ----

    private static long toId(Member member) {

        return Long.parseLong(member.id());
    }

    private Member createMember(Member.Company of) {

        return accountService.create("document-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {

        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    /* 승인본 v1이 있는 공개된 건 */
    private long createPublished(boolean direct) {
        long handover = createHandover("approved", direct);
        Member requester = direct ? supervisor : writer;

        long request = jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by,
                    decided_by, decided_at)
                values (?, ?, 1, ?::jsonb, 'approved', ?, ?, now()) returning id
                """, Long.class, Long.parseLong(company.id()), handover, CONTENT.formatted("매월 말일"),
                toId(requester), toId(supervisor));
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                select company_id, handover_id, 1, id, content from approval_requests where id = ?
                """, request);

        return handover;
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

        if (direct) {
            jdbc.update("""
                    update handover_access set ended_at = now(), end_reason = 'direct_write'
                     where handover_id = ? and member_id = ?
                    """, id, toId(writer));
        }

        return id;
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

    /* v2부터는 답변을 마친 문의에서만 생긴다 (handover_documents_origin) */
    private void addSecondVersion(long handoverId) {
        long message = jdbc.queryForObject("""
                insert into betabot_messages (company_id, handover_id, member_id, document_id, client_question_id,
                    question, result)
                select company_id, handover_id, ?, id, gen_random_uuid(), '정산일이 바뀌었나요?', 'unknown'
                  from handover_documents where handover_id = ? returning id
                """, Long.class, toId(successor), handoverId);
        long inquiry = jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status, answer,
                    answered_by, answered_at)
                values (?, ?, ?, ?, '정산일이 바뀌었나요?', 'answered', '매월 25일이에요.', ?, now()) returning id
                """, Long.class, Long.parseLong(company.id()), handoverId, message, toId(successor), toId(supervisor));
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, inquiry_id, content)
                values (?, ?, 2, ?, ?::jsonb)
                """, Long.parseLong(company.id()), handoverId, inquiry, CONTENT.formatted("매월 25일"));
    }
}
