package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.repository.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

// 건 종료에서 쓰는 쿼리 확인. 테스트마다 되돌린다
@SpringBootTest
@Transactional
class CloseRepositoryIntegrationTest {
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired InvitationRepository invitations;
    @Autowired HandoverRepository handovers;
    @Autowired HandoverMetricRepository metrics;
    @Autowired CloseJobRepository jobs;
    @Autowired Sessions sessions;
    @Autowired JdbcTemplate jdbc;
    private Member owner;
    private long company;

    @BeforeEach
    void setup() {
        owner = accounts.create("c" + UUID.randomUUID() + "@example.org", companies.save(new Member.Company("회사")), "test");
        company = Long.parseLong(owner.company.id());
        accounts.find(owner.email);   // 저장을 내려보낸다
    }

    private long handover(String status) {
        return jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), ?, 'collecting') returning id
                """, Long.class, company, status);
    }

    private long job(long handover, String kind, String status) {
        return jdbc.queryForObject("""
                insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, lease_token, finished_at)
                values (?, ?, ?, ?, gen_random_uuid(), gen_random_uuid()::text,
                        case when ? = 'running' then gen_random_uuid() end,
                        case when ? = 'succeeded' then now() end) returning id
                """, Long.class, company, handover, kind, status, status, status);
    }

    private long request(long handover, int no, String status) {
        return jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                values (?, ?, ?, '{}', ?, ?) returning id
                """, Long.class, company, handover, no, status, Long.valueOf(owner.id()));
    }

    private long message(long handover, long document, String result, Integer responseMs) {
        return jdbc.queryForObject("""
                insert into betabot_messages (company_id, handover_id, member_id, document_id, client_question_id,
                                              question, result, response_ms)
                values (?, ?, ?, ?, gen_random_uuid(), '질문', ?, ?) returning id
                """, Long.class, company, handover, Long.valueOf(owner.id()), document, result, responseMs);
    }

    @Test
    @DisplayName("종료할 때 반려·답변·문의 수를 그 건에서만 센다")
    void capturesCountsOfOnlyTheClosingHandover() {
        long target = handover("approved"), other = handover("approved");
        for (long h : new long[] {target, other}) {
            request(h, 1, "rejected");
            long approved = request(h, 2, "approved");
            long document = jdbc.queryForObject("""
                    insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                    values (?, ?, 1, ?, '{}') returning id
                    """, Long.class, company, h, approved);
            message(h, document, "answered", 300);
            message(h, document, "error", null);
            long first = message(h, document, "unknown", 100), second = message(h, document, "unknown", 200);
            jdbc.update("""
                    insert into inquiries (company_id, handover_id, message_id, sender_id, content, status,
                                           answered_by, answered_at)
                    values (?, ?, ?, ?, '문의', 'waiting', null, null), (?, ?, ?, ?, '문의', 'answered', ?, now())
                    """, company, h, first, Long.valueOf(owner.id()),
                    company, h, second, Long.valueOf(owner.id()), Long.valueOf(owner.id()));
        }

        assertEquals(1, metrics.capture(company, target, sessions.now()));

        var row = jdbc.queryForMap("""
                select rejection_count, answered_count, unknown_count, response_ms::text as response_ms,
                       inquiry_count, inquiry_answered_count from handover_metrics where handover_id = ?
                """, target);
        assertEquals(Map.of("rejection_count", 1, "answered_count", 1, "unknown_count", 2,
                "response_ms", "{300,100,200}", "inquiry_count", 2, "inquiry_answered_count", 1), row);
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from handover_metrics where handover_id = ?", Integer.class, other));
    }

    @Test
    @DisplayName("대화가 없는 건은 0과 빈 배열로 남기고, 다른 회사 번호로는 남기지 않는다")
    void capturesEmptyHandover() {
        long id = handover("drafting");
        assertEquals(0, metrics.capture(company + 1, id, sessions.now()));
        assertEquals(1, metrics.capture(company, id, sessions.now()));
        assertEquals("{}", jdbc.queryForObject(
                "select response_ms::text from handover_metrics where handover_id = ?", String.class, id));
    }

    @Test
    @DisplayName("끝나지 않은 작업만 멈추고, 종료 작업은 처음 이유로 한 번만 접수한다")
    void stopsOpenJobsAndEnqueuesCloseOnce() {
        long id = handover("closed"), other = handover("drafting");
        long waiting = job(id, "draft", "waiting"), running = job(id, "material_process", "running");
        long done = job(id, "draft", "succeeded"), untouched = job(other, "draft", "waiting");

        jobs.enqueue(company, id, "before_approval");
        jobs.enqueue(company, id, "deadline");
        jobs.stopOthers(company, id);

        for (long stopped : new long[] {waiting, running})
            assertEquals(1, jdbc.queryForObject("""
                    select count(*) from jobs where id = ? and status = 'stopped' and finished_at is not null
                      and lease_token is null and error_code is null
                    """, Integer.class, stopped));
        assertEquals("succeeded", jdbc.queryForObject("select status from jobs where id = ?", String.class, done));
        assertEquals("waiting", jdbc.queryForObject("select status from jobs where id = ?", String.class, untouched));
        assertEquals(List.of("waiting/before_approval"), jdbc.queryForList("""
                select status || '/' || (payload ->> 'closeReason') from jobs where handover_id = ? and kind = 'close'
                """, String.class, id));
    }

    @Test
    @DisplayName("종료된 건의 초대는 보낸 초대 목록에서 숨긴다")
    void hidesInvitationsOfClosedHandover() {
        long open = handover("drafting"), closed = handover("closed");
        for (Long h : Arrays.asList(open, closed, null))
            jdbc.update("""
                    insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                                             sent_at, expires_at)
                    values (?, ?, ?, 'x@example.org', 'pending', gen_random_uuid()::text, ?, now(), now() + interval '24 hours')
                    """, company, h, h == null ? "supervisor" : "successor", Long.valueOf(owner.id()));

        assertEquals(Arrays.asList(Long.toString(open), null),
                invitations.findOpenBySender(Long.parseLong(owner.id())).stream().map(i -> i.caseId).toList());
    }

    @Test
    @DisplayName("닫은 건은 기한이 남아도 접근할 수 없고 기한 목록에도 나오지 않는다")
    void closedHandoverIsInactive() {
        var now = sessions.now();
        long id = handover("approved");
        jdbc.update("update handovers set close_due_at = ? where id = ?", now.minusSeconds(1), id);
        var h = handovers.find(Long.toString(id));
        assertTrue(handovers.findByDueLessThanEqualAndStatusNotOrderById(now, "closed").contains(h));

        h.due = now.plusDays(1);
        assertTrue(h.active(now));
        h.close();
        assertFalse(h.active(now));
        h.due = now.minusSeconds(1);
        assertFalse(handovers.findByDueLessThanEqualAndStatusNotOrderById(now, "closed").contains(h));
    }
}
