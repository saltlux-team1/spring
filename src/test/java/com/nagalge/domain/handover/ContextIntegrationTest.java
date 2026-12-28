package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.repository.AuditRepository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.CasePurge;
import com.nagalge.domain.handover.service.DueCloseScheduler;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.domain.knowledge.service.GraphCaseCleanup;
import com.nagalge.domain.notification.repository.NotificationRepository;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
class ContextIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired Sessions sessions;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired AuditRepository store;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationService notifications;
    @Autowired NotificationRepository outbox;
    @Autowired HandoverRepository repository;
    @Autowired HandoverService cases;
    @Autowired DueCloseScheduler dueClose;
    @Autowired CasePurge purge;
    @Autowired AuditService audit;
    @Autowired Driver neo4j;
    @Autowired(required = false) GraphCaseCleanup graphCleanup;
    @MockitoBean MailSender mail;
    private final String base = "/api/v1";
    private Member owner;
    private Cookie cookie;
    private String suffix;
    private String body;

    @BeforeEach
    void setup() throws Exception {
        suffix = UUID.randomUUID().toString();
        owner =
                accounts.create(
                        "owner" + suffix + "@example.org",
                        companies.save(new Member.Company("회사")),
                        "test");
        owner.grant("company_admin");
        owner.grant("supervisor");
        owner = members.save(owner);
        cookie = login(owner);
        body =
                """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"a%s@example.org","role":"predecessor"},
                "successor":{"email":"b%s@example.org"}}
                """
                        .formatted(suffix, suffix);
    }

    private Cookie login(Member m) throws Exception {
        String password = m.has("super_admin") ? "local-test" : "test";
        return request(post(base + "/auth/login"), null,
                json.writeValueAsString(Map.of("email", m.email, "password", password)), null)
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private ResultActions request(
            MockHttpServletRequestBuilder req, Cookie session, String body, UUID key)
            throws Exception {
        if (session != null) req.cookie(session);
        if (body != null) req.contentType("application/json").content(body);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private String field(ResultActions result, String pointer) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray())
                .at(pointer)
                .asString();
    }

    private String create() throws Exception {
        return field(
                request(post(base + "/handovers"), cookie, body, UUID.randomUUID())
                        .andExpect(status().isCreated()),
                "/handover/id");
    }

    // 종료를 확정한 건의 데이터를 지운다 (JOB-09가 하는 일)
    private void purge(String id) {
        assertTrue(repository.find(id).closed());
        purge.purge(owner.company.id(), id, "before_approval");
    }

    private String link(String email) {
        notifications.deliver();
        return mockingDetails(mail).getInvocations().stream()
                .map(
                        i ->
                                (com.nagalge.domain.notification.entity.Notification.Mail)
                                        i.getArgument(0))
                .filter(m -> m.to().equals(email) && m.kind().equals("invitation"))
                .findFirst()
                .orElseThrow()
                .content()
                .split("/invitations/")[1];
    }

    private Cookie signup(String token) throws Exception {
        return request(
                        post(base + "/invitations/" + token + "/signup"),
                        null,
                        "{\"password\":\"test\",\"passwordConfirm\":\"test\"}",
                        null)
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getCookie("nagalge_session");
    }

    @Test
    void sessionAndInvitation() throws Exception {
        var login =
                request(
                                post(base + "/auth/login"),
                                null,
                                "{\"email\":\"ROOT@example.org\",\"password\":\"local-test\"}",
                                null)
                        .andExpect(status().isOk())
                        .andExpect(cookie().httpOnly("nagalge_session", true))
                        .andExpect(cookie().secure("nagalge_session", true));
        var root = login.andReturn().getResponse().getCookie("nagalge_session");
        String email = "d" + suffix + "@example.org";
        request(
                        post(base + "/admin/companies"),
                        root,
                        "{\"name\":\"회사\",\"adminEmail\":\"" + email + "\"}",
                        UUID.randomUUID())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.invitation.token").doesNotExist());
        String token = link(email);
        mvc.perform(get(base + "/invitations/" + token))
                .andExpect(jsonPath("$.accountExists").value(false));
        var d = signup(token);
        mvc.perform(get(base + "/invitations/" + token)).andExpect(status().isNotFound());
        request(
                        post(base + "/company/supervisors"),
                        d,
                        "{\"selfAsSupervisor\":true}",
                        UUID.randomUUID())
                .andExpect(status().isOk());
        mvc.perform(get(base + "/me").cookie(d)).andExpect(jsonPath("$.menus.length()").value(2));
        mvc.perform(post(base + "/auth/logout").cookie(d)).andExpect(status().isNoContent());
        mvc.perform(get(base + "/me").cookie(d)).andExpect(status().isUnauthorized());
        mvc.perform(post(base + "/auth/logout")).andExpect(status().isNoContent());
    }

    @Test
    void standardFormVersionAndSnapshot() throws Exception {
        String path = base + "/company/form";
        String form =
                "{\"sections\":[{\"name\":\"업무\",\"questions\":[{\"text\":\"절차\",\"required\":true}]}]}";
        var first =
                request(post(path), cookie, form, UUID.randomUUID())
                        .andExpect(status().isCreated());
        String question = field(first, "/form/sections/0/questions/0/id");
        request(post(base + "/handovers"), cookie, body, UUID.randomUUID())
                .andExpect(status().isUnprocessableContent());
        body =
                body.replace("\"questions\"", "\"standardFormVersionNo\":1,\"questions\"")
                        .replace(
                                "\"sectionName\"",
                                "\"sourceQuestionId\":\"" + question + "\",\"sectionName\"");
        request(post(base + "/handovers"), cookie, body.replace("true", "false"), UUID.randomUUID())
                .andExpect(jsonPath("$.businessCode").value("STANDARD_QUESTION_LOCKED"));
        String id = create();
        String edit = "{\"baseVersionNo\":1," + form.substring(1).replace("절차", "변경");
        request(put(path), cookie, edit, null).andExpect(status().isOk());
        request(put(path), cookie, edit, null).andExpect(status().isConflict());
        mvc.perform(get(path).cookie(cookie)).andExpect(jsonPath("$.form.versionNo").value(2));
        assertEquals("절차", transactions.execute(status -> repository.find(id).snapshot().questions().getFirst().text()));
    }

    @Test
    void directWriteAndDeletion() throws Exception {
        UUID key = UUID.randomUUID();
        String path = base + "/handovers";
        var first = request(post(path), cookie, body, key).andExpect(status().isCreated());
        String id = field(first, "/handover/id");
        var replay = request(post(path), cookie, body, key).andExpect(jsonPath("$.handover.id").value(id));
        assertEquals(field(first, "/handover/openedAt"), field(replay, "/handover/openedAt"));
        request(post(path), cookie, body.replace("절차", "다름"), key).andExpect(status().isConflict());
        Cookie writer = signup(link("a" + suffix + "@example.org"));
        path += "/" + id;
        mvc.perform(get(path).cookie(writer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.participants.length()").value(0));
        request(post(path + "/direct-write"), writer, null, UUID.randomUUID())
                .andExpect(status().isForbidden());
        request(post(path + "/direct-write"), cookie, null, UUID.randomUUID())
                .andExpect(status().isOk());
        mvc.perform(get(path).cookie(writer)).andExpect(status().isNotFound());
        mvc.perform(get(base + "/handovers").cookie(writer))
                .andExpect(jsonPath("$.items.length()").value(0));
        UUID deletion = UUID.randomUUID();
        for (int i = 0; i < 2; i++)
            request(delete(path), cookie, null, deletion).andExpect(status().isNoContent());
        mvc.perform(get(path).cookie(cookie)).andExpect(status().isNotFound());
        purge(id);
        assertNull(repository.find(id));
        // 삭제가 끝난 뒤에도 같은 요청은 204를 다시 준다
        request(delete(path), cookie, null, deletion).andExpect(status().isNoContent());
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from audit_logs where request_key = ? and action = 'deleted'",
                Integer.class, deletion));
        request(delete(path), cookie, null, UUID.randomUUID()).andExpect(status().isNotFound());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NAGALGE_NEO4J_CASE_CLEANUP_ENABLED", matches = "true")
    void manualDeletionRemovesOnlyTheMatchingCompanyAndHandoverGraph() throws Exception {
        var target = new GraphScope(owner.company.id(), create());
        var sameCompany = new GraphScope(owner.company.id(), create());
        var differentCompany = new GraphScope(companies.save(new Member.Company("다른 회사")).id(), target.handover());
        seedGraph(target);
        seedGraph(sameCompany);
        seedGraph(differentCompany);
        var sameCompanyBefore = graphState(sameCompany);
        var differentCompanyBefore = graphState(differentCompany);
        assertEquals(7, graphState(target).markers().size());
        assertEquals(5, graphState(target).links());

        var key = UUID.randomUUID();
        request(delete(base + "/handovers/" + target.handover()), cookie, null, key).andExpect(status().isNoContent());
        request(delete(base + "/handovers/" + target.handover()), cookie, null, key).andExpect(status().isNoContent());
        purge(target.handover());

        assertEquals(new GraphState(List.of(), 0), graphState(target));
        assertEquals(0, cleanupTickets(target));
        assertEquals(sameCompanyBefore, graphState(sameCompany));
        assertEquals(differentCompanyBefore, graphState(differentCompany));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NAGALGE_NEO4J_CASE_CLEANUP_ENABLED", matches = "true")
    void scheduledExpiryUsesTheSameScopedGraphCleanup() throws Exception {
        var target = new GraphScope(owner.company.id(), create());
        var survivor = new GraphScope(owner.company.id(), create());
        cases.review(owner, target.handover(), "approval_pending");
        cases.review(owner, target.handover(), "approved");
        seedGraph(target);
        seedGraph(survivor);
        var survivorBefore = graphState(survivor);
        var handover = repository.find(target.handover());
        handover.due = sessions.now().minusSeconds(1);
        repository.save(handover);

        dueClose.run();
        purge(target.handover());

        assertNull(repository.find(target.handover()));
        assertEquals(new GraphState(List.of(), 0), graphState(target));
        assertEquals(survivorBefore, graphState(survivor));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NAGALGE_NEO4J_CASE_CLEANUP_ENABLED", matches = "true")
    void rolledBackClosureKeepsTheGraphEvenWhenTheCleanupRequestIsRetried() throws Exception {
        var target = new GraphScope(owner.company.id(), create());
        seedGraph(target);
        var before = graphState(target);
        var key = UUID.randomUUID();
        String path = base + "/handovers/" + target.handover();

        transactions.executeWithoutResult(status -> {
            assertDoesNotThrow(() -> request(delete(path), cookie, null, key).andExpect(status().isNoContent()));
            purge(target.handover());
            status.setRollbackOnly();
        });
        graphCleanup.retryPending();

        assertNotNull(repository.find(target.handover()));
        assertEquals(before, graphState(target));
        assertEquals(1, cleanupTickets(target));
        request(delete(path), cookie, null, key).andExpect(status().isNoContent());
        purge(target.handover());
        assertEquals(new GraphState(List.of(), 0), graphState(target));
        assertEquals(0, cleanupTickets(target));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NAGALGE_NEO4J_CASE_CLEANUP_ENABLED", matches = "true")
    void failedCleanupPreservesTheOtherGraphAndCanBeRetriedSafely() throws Exception {
        var target = new GraphScope(owner.company.id(), create());
        var survivor = new GraphScope(owner.company.id(), create());
        seedGraph(target);
        seedGraph(survivor);
        var targetBefore = graphState(target);
        var survivorBefore = graphState(survivor);
        var linkParameters = Map.<String, Object>of("company", target.company(), "from", target.handover(),
                "to", survivor.handover());
        String crossScope = """
                MATCH (a:DraftFact {companyId: $company, handoverId: $from, factId: 'fake-draft'}),
                      (b:DraftFact {companyId: $company, handoverId: $to, factId: 'fake-draft'})
                """;
        neo4j.executableQuery(crossScope + "CREATE (a)-[:TEST_CROSS_SCOPE]->(b)")
                .withParameters(linkParameters).execute();

        request(delete(base + "/handovers/" + target.handover()), cookie, null, UUID.randomUUID())
                .andExpect(status().isNoContent());
        purge(target.handover());

        assertNull(repository.find(target.handover()));
        assertEquals(targetBefore, graphState(target));
        assertEquals(survivorBefore, graphState(survivor));
        assertEquals(1, cleanupTickets(target));
        neo4j.executableQuery(crossScope + "MATCH (a)-[edge:TEST_CROSS_SCOPE]->(b) DELETE edge")
                .withParameters(linkParameters).execute();
        graphCleanup.retryPending();
        assertEquals(new GraphState(List.of(), 0), graphState(target));
        assertEquals(0, cleanupTickets(target));
        assertEquals(survivorBefore, graphState(survivor));
    }

    private void seedGraph(GraphScope scope) {
        neo4j.executableQuery("""
                CREATE (draft:DraftFact:Fact {companyId: $company, handoverId: $handover, factId: 'fake-draft',
                    marker: '임시 답변'})
                CREATE (chunk:Chunk {companyId: $company, handoverId: $handover, chunkId: '7101', marker: '문서 조각'})
                CREATE (change:DraftGraphUpdate {companyId: $company, handoverId: $handover, kind: 'WORK_EDIT',
                    targetId: '801', marker: '작업본 수정'})
                CREATE (version:ApprovedGraphVersion {companyId: $company, handoverId: $handover,
                    graphRevision: 'fake-approval', published: true, marker: '승인 버전'})
                CREATE (fact:ApprovedFact {companyId: $company, handoverId: $handover, graphRevision: 'fake-approval',
                    questionId: '801', marker: '승인 답변'})
                CREATE (source:ApprovedSource {companyId: $company, handoverId: $handover, graphRevision: 'fake-approval',
                    kind: 'MATERIAL', sourceId: '7101', marker: '승인 출처'})
                CREATE (reply:ApprovedInquiryReply {companyId: $company, handoverId: $handover,
                    graphRevision: 'fake-approval', inquiryId: '9501', marker: '문의 답변'})
                CREATE (draft)-[:SUPPORTED_BY]->(chunk), (change)-[:DRAFT_EVIDENCE]->(draft),
                       (version)-[:HAS_APPROVED_FACT]->(fact), (fact)-[:APPROVED_EVIDENCE]->(source),
                       (version)-[:HAS_INQUIRY_REPLY]->(reply)
                """).withParameters(scope.parameters()).execute();
    }

    private GraphState graphState(GraphScope scope) {
        var row = neo4j.executableQuery("""
                MATCH (node {companyId: $company, handoverId: $handover})
                WHERE node.marker IS NOT NULL
                OPTIONAL MATCH (node)-[link]->({companyId: $company, handoverId: $handover})
                RETURN collect(DISTINCT node.marker) AS markers, count(link) AS links
                """).withParameters(scope.parameters()).execute().records().getFirst();
        return new GraphState(row.get("markers").asList(Value::asString).stream().sorted().toList(),
                row.get("links").asInt());
    }

    private int cleanupTickets(GraphScope scope) {
        return neo4j.executableQuery("""
                MATCH (ticket:GraphCleanupTicket {companyId: $company, handoverId: $handover})
                RETURN count(ticket) AS tickets
                """).withParameters(scope.parameters()).execute().records().getFirst().get("tickets").asInt();
    }

    private record GraphScope(String company, String handover) {
        Map<String, Object> parameters() {
            return Map.of("company", company, "handover", handover);
        }
    }

    private record GraphState(List<String> markers, int links) { }

    @Test
    void crossCompanyAndCancellation() throws Exception {
        String id = create();
        Cookie outsider = login(accounts.find("root@example.org"));
        mvc.perform(get(base + "/handovers/" + id).cookie(outsider))
                .andExpect(status().isNotFound());
        String inv =
                field(
                        mvc.perform(get(base + "/invitations?handoverId=" + id).cookie(cookie)),
                        "/items/0/id");
        String path = base + "/invitations/" + inv;
        String token = link("a" + suffix + "@example.org");
        mvc.perform(post(base + "/invitations/" + token + "/accept").cookie(cookie))
                .andExpect(status().isForbidden());
        mvc.perform(post(path + "/cancel").cookie(cookie)).andExpect(status().isOk());
        request(post(path + "/resend"), cookie, null, UUID.randomUUID())
                .andExpect(status().isTooManyRequests());
        mvc.perform(get(base + "/invitations/" + token)).andExpect(status().isNotFound());
    }

    @Test
    void approvalDeadlineAndReadOnce() throws Exception {
        String id = create();
        String path = base + "/handovers/" + id;
        request(post(path + "/close-declaration"), cookie, null, UUID.randomUUID())
                .andExpect(status().isConflict());
        cases.review(owner, id, "approval_pending");
        cases.review(owner, id, "approved");
        request(delete(path), cookie, null, UUID.randomUUID()).andExpect(status().isConflict());
        request(post(path + "/close-declaration"), cookie, null, UUID.randomUUID())
                .andExpect(status().isOk());
        var h = repository.find(id);
        assertEquals(h.declared.plusDays(7), h.due);
        var inbox =
                mvc.perform(get(base + "/notifications").cookie(cookie))
                        .andExpect(jsonPath("$.items.length()").value(2))
                        .andExpect(jsonPath("$.items[0].isRead").value(false));
        String notice = field(inbox, "/items/0/id");
        String read = base + "/notifications/" + notice + "/read";
        mvc.perform(put(read).cookie(login(accounts.find("root@example.org"))))
                .andExpect(status().isNotFound());
        mvc.perform(put(read).cookie(cookie)).andExpect(status().isNoContent());
        var n = outbox.findAll().stream().filter(x -> x.id().equals(notice)).findFirst().orElseThrow();
        var at = n.readAt;
        assertNotNull(at);
        mvc.perform(put(read).cookie(cookie)).andExpect(status().isNoContent());
        assertEquals(at, outbox.findById(Long.valueOf(notice)).orElseThrow().readAt);
        h.due = sessions.now().minusSeconds(1);
        repository.save(h);
        dueClose.run();
        purge(id);
        assertNull(repository.find(id));
        mvc.perform(get(base + "/notifications").cookie(cookie))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void auditFilterAndAuthorization() throws Exception {
        create();
        String path = base + "/admin/audit-logs";
        mvc.perform(get(path).cookie(cookie)).andExpect(status().isForbidden());
        var root = login(accounts.find("root@example.org"));
        mvc.perform(get(path).param("companyId", owner.company.id()).cookie(root))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].action").value("access_granted"));
        mvc.perform(
                        get(path)
                                .param("from", "2026-01-02T00:00:00Z")
                                .param("to", "2026-01-01T00:00:00Z")
                                .cookie(root))
                .andExpect(jsonPath("$.businessCode").value("INVALID_PERIOD"));
    }

    @Test
    void concurrentCreateAndReplayAfterDeletion() throws Exception {
        UUID key = UUID.randomUUID();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 4; i++)
                tasks.add(
                        pool.submit(
                                () ->
                                        field(
                                                request(
                                                                post(base + "/handovers"),
                                                                cookie,
                                                                body,
                                                                key)
                                                        .andExpect(status().isCreated()),
                                                "/handover/id")));
            String id = tasks.getFirst().get();
            for (var task : tasks) assertEquals(id, task.get());
            assertEquals(1, cases.list(owner.id()).size());
            request(delete(base + "/handovers/" + id), cookie, null, UUID.randomUUID())
                    .andExpect(status().isNoContent());
            String next =
                    field(
                            request(post(base + "/handovers"), cookie, body, key)
                                    .andExpect(status().isCreated()),
                            "/handover/id");
            assertNotEquals(id, next);
        }
    }

    @Test
    void sameCompanySupervisorHasNoAccessAndOtherCompanyCannotJoin() throws Exception {
        String id = create();
        Member another = accounts.create("c" + suffix + "@example.org", owner.company, "test");
        another.grant("supervisor");
        members.save(another);
        mvc.perform(get(base + "/handovers/" + id).cookie(login(another)))
                .andExpect(status().isNotFound());
        Member outside =
                accounts.create(
                        "d" + suffix + "@example.org",
                        companies.save(new Member.Company("외부")),
                        "test");
        outside.grant("company_admin");
        members.save(outside);
        mvc.perform(get(base + "/handovers/" + id).cookie(login(outside)))
                .andExpect(status().isNotFound());
        request(
                        post(base + "/handovers"),
                        cookie,
                        body.replace("a" + suffix, "d" + suffix),
                        UUID.randomUUID())
                .andExpect(jsonPath("$.businessCode").value("MEMBER_OF_OTHER_COMPANY"));
        assertEquals(1, cases.list(owner.id()).size());
    }

    @Test
    void recoveryDoesNotReplayReadOrDuplicateEvent() throws Exception {
        String id = create();
        cases.notifyCase(owner.company.id(), id, "inquiry", "event");
        cases.notifyCase(owner.company.id(), id, "inquiry", "event");
        var notification =
                outbox.findAll().stream()
                        .filter(n -> id.equals(n.caseId) && n.kind.equals("inquiry"))
                        .findFirst()
                        .orElseThrow();
        doThrow(new IllegalStateException())
                .when(mail)
                .send(argThat(m -> m.kind().equals("inquiry")));
        notifications.deliver();
        long noticeId = Long.parseLong(notification.id());
        notification = outbox.findById(noticeId).orElseThrow();
        assertEquals(1, notification.attempts);
        assertNotNull(notification.mail());
        assertEquals(1, notifications.list(owner.id()).size());
        assertFalse(notifications.list(owner.id()).getFirst().isRead());
        notification.nextAttempt = sessions.now().minusSeconds(1);
        outbox.save(notification);
        notifications.deliver();
        notification = outbox.findById(noticeId).orElseThrow();
        assertEquals(2, notification.attempts);
        notification.nextAttempt = sessions.now().minusSeconds(1);
        outbox.save(notification);
        notifications.deliver();
        notification = outbox.findById(noticeId).orElseThrow();
        assertEquals(3, notification.attempts);
        assertNull(notification.mail());
    }

    @Test
    void auditRetentionAndPaging() {
        var root = accounts.find("root@example.org").id();
        for (int i = 0; i < 3; i++)
            audit.record(owner, owner.company.id(), "edited", null, "member", owner.id());
        var first = audit.read(root, owner.company.id(), null, null, "edited", Long.MAX_VALUE, 2);
        assertEquals(2, first.items().size());
        var second =
                audit.read(
                        root,
                        owner.company.id(),
                        null,
                        null,
                        "edited",
                        Long.parseLong(first.nextCursor()),
                        2);
        assertEquals(1, second.items().size());
        assertNull(second.nextCursor());
        assertFalse(first.items().contains(second.items().getFirst()));
        // audit_logs_guard 트리거는 실제 시각으로 1년이 지난 기록만 지우게 하므로 2년 전 기록으로 확인한다
        transactions.executeWithoutResult(status -> {
            long id = jdbc.queryForObject("""
                    insert into audit_logs (company_id, action, request_key, occurred_at)
                    values (?, 'edited', ?, now() - interval '2 years') returning id
                    """, Long.class, Long.valueOf(owner.company.id()), UUID.randomUUID());
            var at = store.findById(id).orElseThrow().view().occurredAt();
            store.expire(at.plusYears(1).minusSeconds(1));
            assertTrue(store.existsById(id));
            store.expire(at.plusYears(1));
            assertFalse(store.existsById(id));
            status.setRollbackOnly();
        });
    }

    @Test
    void expiredJdbcSessionIsRejected() throws Exception {
        mvc.perform(get(base + "/me").cookie(cookie)).andExpect(status().isOk());
        long past = System.currentTimeMillis() - 7200000L;
        assertEquals(1, jdbc.update("""
                update spring_session set last_access_time = ?, expiry_time = ?
                where principal_name = ? and max_inactive_interval = 3600
                """, past, past + 3600000L, owner.id()));
        mvc.perform(get(base + "/me").cookie(cookie))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"));
    }

    @Test
    void securityErrorsAndBcrypt() throws Exception {
        assertTrue(owner.passwordHash().startsWith("$2"));
        mvc.perform(get(base + "/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        mvc.perform(get(base + "/admin/audit-logs").cookie(cookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("FORBIDDEN"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        request(post(base + "/auth/login"), null,
                json.writeValueAsString(Map.of("email", owner.email, "password", "wrong")), null)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("INVALID_CREDENTIALS"));
    }

    @Test
    void failedSecondInvitationRollsBackCaseAuditAndFirstMail() throws Exception {
        long auditCount = store.count();
        long mailCount = outbox.count();
        long requestCount = jdbc.queryForObject("select count(*) from request_replays", Long.class);
        jdbc.execute("alter table invitations add constraint test_failure check (email <> 'b" + suffix + "@example.org')");
        try {
            var input = json.readValue(body, com.nagalge.domain.handover.dto.HandoverDto.Create.class);
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> cases.create(owner.id(), UUID.randomUUID(), input));
            assertTrue(cases.list(owner.id()).isEmpty());
            assertEquals(auditCount, store.count());
            assertEquals(mailCount, outbox.count());
            assertEquals(requestCount, jdbc.queryForObject("select count(*) from request_replays", Long.class));
        } finally {
            jdbc.execute("alter table invitations drop constraint test_failure");
        }
    }
}
