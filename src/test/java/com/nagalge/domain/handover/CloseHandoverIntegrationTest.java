package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.*;
import com.nagalge.domain.notification.entity.Notification.Mail;
import com.nagalge.domain.notification.service.*;
import com.nagalge.global.exception.BusinessException;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.*;

// API-019 승인 전 종료. 종료를 확정하고 삭제 작업을 접수하는 데까지 확인한다
@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class CloseHandoverIntegrationTest {
    private static final String BASE = "/api/v1";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired HandoverRepository repository;
    @Autowired HandoverService cases;
    @Autowired CasePurge purge;
    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    private Member owner;
    private Cookie cookie;
    private String writerEmail, successorEmail, body;

    @BeforeEach
    void setup() throws Exception {
        String suffix = UUID.randomUUID() + "@example.org";
        owner = accounts.create("owner" + suffix, companies.save(new Member.Company("회사")), "test");
        owner.grant("supervisor");
        owner = members.save(owner);
        writerEmail = "a" + suffix;
        successorEmail = "b" + suffix;
        cookie = send(post(BASE + "/auth/login"), null,
                json.writeValueAsString(Map.of("email", owner.email, "password", "test")), null)
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        body = """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"%s","role":"predecessor"},"successor":{"email":"%s"}}
                """.formatted(writerEmail, successorEmail);
    }

    private ResultActions send(MockHttpServletRequestBuilder req, Cookie session, String content, Object key)
            throws Exception {
        if (session != null) req.cookie(session);
        if (content != null) req.contentType("application/json").content(content);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private ResultActions close(String id, Cookie session, Object key) throws Exception {
        return send(delete(BASE + "/handovers/" + id), session, null, key);
    }

    private String create(UUID key) throws Exception {
        var response = send(post(BASE + "/handovers"), cookie, body, key).andExpect(status().isCreated());
        return json.readTree(response.andReturn().getResponse().getContentAsByteArray()).at("/handover/id").asString();
    }

    private String create() throws Exception {
        return create(UUID.randomUUID());
    }

    private String link(String email) {
        notifications.deliver();
        return mails(email, "invitation").getFirst().content().split("/invitations/")[1];
    }

    private List<Mail> mails(String to, String kind) {
        return mockingDetails(mail).getInvocations().stream().map(i -> (Mail) i.getArgument(0))
                .filter(m -> m.to().equals(to) && m.kind().equals(kind)).toList();
    }

    private Cookie signup(String email) throws Exception {
        return send(post(BASE + "/invitations/" + link(email) + "/signup"), null,
                "{\"password\":\"test\",\"passwordConfirm\":\"test\"}", null)
                .andExpect(status().isCreated()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    @DisplayName("종료를 확정하면 접근과 진행 작업이 끝나고 기록·메일·삭제 작업이 하나씩 남는다")
    void confirmsCloseAndQueuesDeletion() throws Exception {
        String id = create();
        long key = Long.parseLong(id);
        Cookie writer = signup(writerEmail);
        String successorLink = link(successorEmail);
        jdbc.update("""
                insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, run_at)
                values (?, ?, 'draft', 'waiting', gen_random_uuid(), ?, now() + interval '1 day')
                """, Long.valueOf(owner.company.id()), key, "test/" + id);
        UUID request = UUID.randomUUID();

        for (int i = 0; i < 2; i++)
            close(id, cookie, request).andExpect(status().isNoContent()).andExpect(content().string(""));

        for (Cookie session : List.of(cookie, writer)) {
            send(get(BASE + "/handovers/" + id), session, null, null).andExpect(status().isNotFound());
            send(get(BASE + "/handovers"), session, null, null).andExpect(jsonPath("$.items.length()").value(0));
        }
        send(get(BASE + "/invitations"), cookie, null, null).andExpect(jsonPath("$.items.length()").value(0));
        send(get(BASE + "/invitations/" + successorLink), null, null, null).andExpect(status().isNotFound());
        close(id, cookie, UUID.randomUUID()).andExpect(status().isNotFound());

        assertTrue(repository.find(id).isClosed());
        assertEquals(0, count("select count(*) from handover_access where handover_id = ? and ended_at is null", key));
        assertEquals(2, count(
                "select count(*) from handover_access where handover_id = ? and end_reason = 'before_approval'", key));
        assertEquals(1, count("""
                select count(*) from audit_logs where handover_id = ? and action = 'deleted' and request_key = ?
                """, key, request));
        assertEquals(1, count("select count(*) from handover_metrics where handover_id = ?", key));
        assertEquals("stopped", jdbc.queryForObject(
                "select status from jobs where handover_id = ? and kind = 'draft'", String.class, key));
        assertEquals(List.of("waiting/before_approval"), jdbc.queryForList("""
                select status || '/' || (payload ->> 'closeReason') from jobs where handover_id = ? and kind = 'close'
                """, String.class, key));

        assertEquals(0, count("select count(*) from notifications where handover_id = ?", key));
        notifications.deliver();
        for (String email : List.of(writerEmail, successorEmail)) {
            assertEquals(1, mails(email, "closed").size());
            assertEquals(0, count("select count(*) from notifications where email = ? and kind = 'closed'", email));
        }
        assertTrue(mails(owner.email, "closed").isEmpty());
    }

    @Test
    @DisplayName("승인 요청 중인 건은 종료하고, 승인된 건은 막는다")
    void allowsOnlyBeforeApproval() throws Exception {
        String pending = create();
        cases.review(owner, pending, "approval_pending");
        close(pending, cookie, UUID.randomUUID()).andExpect(status().isNoContent());

        String approved = create();
        cases.review(owner, approved, "approval_pending");
        cases.review(owner, approved, "approved");
        close(approved, cookie, UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("ALREADY_APPROVED"));
        assertEquals("approved", repository.find(approved).status);
        assertEquals(0, count("select count(*) from jobs where handover_id = ? and kind = 'close'",
                Long.valueOf(approved)));
    }

    @Test
    @DisplayName("로그인·권한·건 번호·요청 키를 확인한다")
    void rejectsInvalidRequests() throws Exception {
        String id = create();
        Cookie writer = signup(writerEmail);
        close(id, null, UUID.randomUUID()).andExpect(status().isUnauthorized());
        close(id, writer, UUID.randomUUID()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("FORBIDDEN"));
        for (String wrong : List.of("abc", "0", "999999999999"))
            close(wrong, cookie, UUID.randomUUID()).andExpect(status().isNotFound());
        close(id, cookie, null).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"));
        close(id, cookie, "not-a-uuid").andExpect(status().isUnprocessableContent());
        assertEquals("drafting", repository.find(id).status);
    }

    @Test
    @DisplayName("삭제 감사 기록을 남기지 못하면 503이고 건은 그대로다")
    void auditFailureLeavesHandoverOpen() throws Exception {
        String id = create();
        long key = Long.parseLong(id);
        UUID request = UUID.randomUUID();
        jdbc.execute("alter table audit_logs add constraint test_close_failure "
                + "check (handover_id <> " + key + " or action <> 'deleted') not valid");
        try {
            close(id, cookie, request).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.businessCode").value("AUDIT_WRITE_FAILED"));
        } finally {
            jdbc.execute("alter table audit_logs drop constraint test_close_failure");
        }
        send(get(BASE + "/handovers/" + id), cookie, null, null).andExpect(status().isOk());
        assertEquals(0, count("select count(*) from handover_metrics where handover_id = ?", key));
        assertEquals(0, count("select count(*) from jobs where handover_id = ?", key));
        close(id, cookie, request).andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("같은 요청이 겹쳐도 한 번만 종료한다")
    void concurrentRequestsCloseOnce() throws Exception {
        String id = create();
        UUID request = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 4; i++)
                tasks.add(pool.submit(() -> close(id, cookie, request).andReturn().getResponse().getStatus()));
            for (var task : tasks) assertEquals(204, task.get());
        }
        assertEquals(1, count("select count(*) from audit_logs where request_key = ? and action = 'deleted'", request));
        assertEquals(1, count("select count(*) from jobs where handover_id = ? and kind = 'close'", Long.valueOf(id)));
    }

    @Test
    @DisplayName("승인과 겹치면 먼저 저장된 쪽만 남는다")
    void approvalAndCloseAreExclusive() throws Exception {
        String id = create();
        cases.review(owner, id, "approval_pending");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var closing = pool.submit(() -> {
                start.await();
                return close(id, cookie, UUID.randomUUID()).andReturn().getResponse().getStatus();
            });
            var approving = pool.submit(() -> {
                start.await();
                try {
                    cases.review(owner, id, "approved");
                    return true;
                } catch (BusinessException e) {
                    return false;
                }
            });
            start.countDown();
            boolean approved = approving.get();
            assertEquals(approved ? 409 : 204, closing.get());
            assertEquals(approved ? "approved" : "closed", repository.find(id).status);
        }
    }

    @Test
    @DisplayName("삭제를 기다리는 동안 같은 생성 키로 새 건을 만들 수 있다")
    void createKeyIsReusableBeforePurge() throws Exception {
        UUID key = UUID.randomUUID();
        String id = create(key);
        close(id, cookie, UUID.randomUUID()).andExpect(status().isNoContent());
        assertNotEquals(id, create(key));
    }

    @Test
    @DisplayName("데이터 삭제는 종료된 그 건만 지우고 감사 기록과 지표는 남긴다")
    void purgeRemovesOnlyClosedHandover() throws Exception {
        String id = create(), other = create();
        long key = Long.parseLong(id);
        String company = owner.company.id();
        assertThrows(IllegalStateException.class, () -> purge.purge(company, id, "before_approval"));
        close(id, cookie, UUID.randomUUID()).andExpect(status().isNoContent());
        assertThrows(IllegalStateException.class, () -> purge.purge("1" + company, id, "before_approval"));

        purge.purge(company, id, "before_approval");
        purge.purge(company, id, "before_approval");

        assertNull(repository.find(id));
        for (String table : List.of("invitations", "handover_access", "handover_questions", "jobs"))
            assertEquals(0, count("select count(*) from " + table + " where handover_id = ?", key), table);
        assertEquals(1, count("select count(*) from handover_metrics where handover_id = ?", key));
        assertEquals(1, count("select count(*) from audit_logs where handover_id = ? and action = 'deleted'", key));
        send(get(BASE + "/handovers/" + other), cookie, null, null).andExpect(status().isOk());
        send(get(BASE + "/invitations"), cookie, null, null).andExpect(jsonPath("$.items.length()").value(2));
    }
}
