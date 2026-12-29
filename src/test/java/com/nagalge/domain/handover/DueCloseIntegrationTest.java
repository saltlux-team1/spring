package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.*;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.global.exception.BusinessException;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.*;
import java.util.concurrent.*;

// JOB-13 기한 종료. 종료를 확정하고 삭제 작업을 접수하는 데까지 확인한다
@SpringBootTest
class DueCloseIntegrationTest {
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired HandoverRepository repository;
    @Autowired HandoverService cases;
    @Autowired DueCloseScheduler dueClose;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    private Member owner;

    @BeforeEach
    void setup() {
        owner = accounts.create("owner" + UUID.randomUUID() + "@example.org",
                companies.save(new Member.Company("회사")), "test");
        owner.grant("supervisor");
        owner = members.save(owner);
    }

    private String create() {
        String suffix = UUID.randomUUID() + "@example.org";
        return cases.create(owner.id(), UUID.randomUUID(), new Create(null,
                List.of(new Question(null, "업무", "절차", true)),
                new Writer("a" + suffix, "predecessor"), new Successor("b" + suffix))).handover().id();
    }

    private String approved() {
        String id = create();
        cases.review(owner, id, "approval_pending");
        cases.review(owner, id, "approved");
        return id;
    }

    private String declared() {
        String id = approved();
        cases.change(owner.id(), id, UUID.randomUUID(), false);
        return id;
    }

    private String due(String id) {
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", Long.valueOf(id));
        return id;
    }

    private int count(String table, String id, String where) {
        return jdbc.queryForObject("select count(*) from " + table + " where handover_id = ? and " + where,
                Integer.class, Long.valueOf(id));
    }

    // 한 번만 종료되고 종료 사유가 삭제 작업·접근 권한에 똑같이 남았는지
    private void assertClosedOnce(String id, String reason) {
        assertTrue(repository.find(id).closed());
        assertEquals(List.of("waiting/" + reason), jdbc.queryForList("""
                select status || '/' || (payload ->> 'closeReason') from jobs where handover_id = ? and kind = 'close'
                """, String.class, Long.valueOf(id)));
        assertEquals(0, count("handover_access", id, "ended_at is null"));
        assertEquals(1, count("handover_access", id, "end_reason = '" + reason + "'"));
        assertEquals(1, count("audit_logs", id, "action = 'deleted' and actor_member_id is null"));
        assertEquals(1, count("handover_metrics", id, "first_approved_at is not null"));
        assertEquals(0, count("notifications", id, "true"));
    }

    private void assertOpen(String id, String status) {
        assertEquals(status, repository.find(id).status);
        assertEquals(0, count("jobs", id, "kind = 'close'"));
        assertEquals(0, count("audit_logs", id, "action = 'deleted'"));
        assertEquals(0, count("handover_metrics", id, "true"));
        assertEquals(1, count("handover_access", id, "ended_at is null"));
    }

    @Test
    @DisplayName("종료일이 된 건만 종료하고, 선언했는지에 따라 사유를 나눈다")
    void closesOnlyDueHandovers() {
        String deadline = due(approved()), declared = due(declared());
        String approved = approved(), waiting = declared(), drafting = create();

        // 종료 처리 전에도 종료일이 지나면 볼 수 없다
        assertThrows(BusinessException.class, () -> cases.detail(owner.id(), deadline));
        dueClose.run();
        dueClose.run();

        assertClosedOnce(deadline, "deadline");
        assertClosedOnce(declared, "declared");
        assertOpen(approved, "approved");
        assertOpen(waiting, "approved");
        assertOpen(drafting, "drafting");
    }

    @Test
    @DisplayName("한 건이 실패해도 나머지를 종료하고, 실패한 건은 다음 회차에 종료한다")
    void failureDoesNotBlockOthers() {
        String broken = due(approved()), next = due(approved());
        jdbc.execute("alter table audit_logs add constraint test_due_close_failure "
                + "check (handover_id <> " + broken + " or action <> 'deleted') not valid");
        try {
            dueClose.run();
            assertOpen(broken, "approved");
            assertClosedOnce(next, "deadline");
            assertThrows(BusinessException.class, () -> cases.detail(owner.id(), broken));
        } finally {
            jdbc.execute("alter table audit_logs drop constraint test_due_close_failure");
        }
        dueClose.run();
        assertClosedOnce(broken, "deadline");
    }

    @Test
    @DisplayName("여러 서버가 함께 돌아도 건마다 한 번만 종료한다")
    void concurrentRunsCloseOnce() throws Exception {
        var ids = List.of(due(approved()), due(approved()), due(declared()));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 4; i++)
                tasks.add(pool.submit(() -> {
                    start.await();
                    int closed = 0;
                    for (String id : ids) if (cases.closeDue(Long.parseLong(id))) closed++;
                    return closed;
                }));
            start.countDown();
            int closed = 0;
            for (var task : tasks) closed += task.get();
            assertEquals(3, closed);
        }
        assertClosedOnce(ids.get(0), "deadline");
        assertClosedOnce(ids.get(1), "deadline");
        assertClosedOnce(ids.get(2), "declared");
    }

    @Test
    @DisplayName("목록을 읽은 뒤 기한이 미뤄졌거나 이미 지워진 건은 건너뛴다")
    void rechecksDueAfterLock() {
        String id = approved(), drafting = create();
        assertFalse(cases.closeDue(Long.parseLong(id)));
        assertFalse(cases.closeDue(Long.parseLong(drafting)));
        assertFalse(cases.closeDue(Long.MAX_VALUE));
        assertOpen(id, "approved");
        assertOpen(drafting, "drafting");
    }

    @Test
    @DisplayName("평가 전용 건은 종료일을 가질 수 없어 대상이 되지 않는다")
    void evaluationHandoverHasNoDueDate() {
        var e = assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                insert into handovers (company_id, request_key, status, material_status, is_evaluation, close_due_at)
                values (?, gen_random_uuid(), 'approved', 'collecting', true, now())
                """, Long.valueOf(owner.company.id())));
        assertTrue(e.getMessage().contains("handovers_evaluation_no_close"));
    }
}
