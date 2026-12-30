package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.repository.*;
import com.nagalge.domain.handover.service.*;
import com.nagalge.domain.material.service.storage.MaterialStorage;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.global.exception.BusinessException;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

// JOB-09 종료 작업을 실제 DB와 파일로 확인한다. LangSmith 호출만 가짜로 바꾼다
@SpringBootTest
class CloseJobIntegrationTest {
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired HandoverService cases;
    @Autowired HandoverRepository repository;
    @Autowired CloseJobRepository jobs;
    @Autowired CloseJobWorker worker;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean MaterialStorage storage;
    @MockitoBean TraceDeletionClient traces;
    @MockitoBean MailSender mail;
    private Member owner;
    private String company;

    @BeforeEach
    void setup() {
        // 같은 DB를 쓰는 다른 테스트가 남긴 종료 작업은 건드리지 않는다
        jdbc.update("update jobs set run_at = now() + interval '1 day' where kind = 'close' and finished_at is null");
        owner = accounts.create("owner" + UUID.randomUUID() + "@example.org",
                companies.save(new Member.Company("회사")), "test");
        owner.grant("supervisor");
        owner = members.save(owner);
        company = owner.company.id();
    }

    private String create() {
        String suffix = UUID.randomUUID() + "@example.org";
        return cases.create(owner.id(), UUID.randomUUID(), new Create(null,
                List.of(new Question(null, "업무", "절차", true)),
                new Writer("a" + suffix, "predecessor"), new Successor("b" + suffix))).handover().id();
    }

    private Path file(String id) {
        byte[] content = "원본".getBytes();

        return storage.read(storage.save(company, id, new ByteArrayResource(content), content.length), file -> file);
    }

    private void close(String id) {
        cases.delete(owner.id(), id, UUID.randomUUID());
    }

    private void makeDue(String id) {
        jdbc.update("update jobs set run_at = now() where handover_id = ? and kind = 'close'", Long.valueOf(id));
    }

    // 상태/시도 횟수/오류 코드/다음 시도까지 남은 시간(초, 10초 단위로 올림)
    private String job(String id) {
        return jdbc.queryForObject("""
                select concat_ws('/', status, attempts, error_code,
                                 (ceil(extract(epoch from run_at - now()) / 10) * 10)::int)
                from jobs where handover_id = ? and kind = 'close'
                """, String.class, Long.valueOf(id));
    }

    private int count(String table, String id) {
        return jdbc.queryForObject("select count(*) from " + table + " where handover_id = ?", Integer.class,
                Long.valueOf(id));
    }

    @Test
    @DisplayName("종료한 건의 기록·파일·데이터만 지우고 감사 기록과 지표를 남긴다")
    void deletesOnlyClosedHandover() {
        String id = create(), other = create();
        Path mine = file(id), survivor = file(other);
        close(id);

        assertTrue(worker.runNext());
        assertFalse(worker.runNext());

        verify(traces).delete(eq(company), eq(id), startsWith("close-"));
        verifyNoMoreInteractions(traces);
        assertNull(repository.find(id));
        for (String table : List.of("jobs", "invitations", "handover_access")) assertEquals(0, count(table, id), table);
        assertTrue(Files.notExists(mine));
        assertEquals(1, count("handover_metrics", id));
        assertTrue(count("audit_logs", id) > 0);
        assertTrue(Files.exists(survivor));
        assertNotNull(cases.get(owner.id(), other));
    }

    @Test
    @DisplayName("문항을 가리키는 행이 하나만 있어도 건을 지운다")
    void deletesRowsReferencingQuestions() {
        String draft = create(), followup = create(), betabot = create();
        addWorkItem(draft);
        addFollowup(followup);
        addApprovedDocuments(betabot);

        for (String id : List.of(draft, followup, betabot)) {
            close(id);
            assertTrue(worker.runNext());
            assertNull(repository.find(id));
        }
    }

    @Test
    @DisplayName("작업본부터 승인본, 대화, 문의까지 있는 건을 모두 지우고 다른 건은 남긴다")
    void deletesFullyWrittenHandover() {
        String id = create(), other = create();
        for (String handoverId : List.of(id, other)) {
            addWorkItem(handoverId);
            addFollowup(handoverId);
            addApprovedDocuments(handoverId);
        }
        close(id);

        assertTrue(worker.runNext());

        assertNull(repository.find(id));
        for (String table : List.of("handover_questions", "work_items", "followup_questions", "approval_requests",
                "handover_documents", "betabot_messages", "betabot_evidences", "inquiries", "jobs")) {
            assertEquals(0, count(table, id), table);
            if (!table.equals("jobs")) assertTrue(count(table, other) > 0, table);
        }
        assertEquals(1, count("handover_metrics", id));
        assertTrue(count("audit_logs", id) > 0);
    }

    private Long questionId(String id) {
        return jdbc.queryForObject("select id from handover_questions where handover_id = ?", Long.class,
                Long.valueOf(id));
    }

    private void addWorkItem(String id) {
        jdbc.update("insert into work_items (company_id, handover_id, question_id, content) values (?, ?, ?, '내용')",
                Long.valueOf(company), Long.valueOf(id), questionId(id));
    }

    private void addFollowup(String id) {
        jdbc.update("""
                insert into followup_questions (company_id, handover_id, question_id, question_text, "trigger", status)
                values (?, ?, ?, '질문', 'empty', 'waiting')
                """, Long.valueOf(company), Long.valueOf(id), questionId(id));
    }

    // 승인본 v1 → 베타봇 답과 근거 → 문의 → 승인본 v2. 서로를 가리키는 행까지 만든다
    private void addApprovedDocuments(String id) {
        Long companyId = Long.valueOf(company);
        Long handoverId = Long.valueOf(id);
        Long memberId = Long.valueOf(owner.id());
        Long requestId = jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                values (?, ?, 1, '{}', 'approved', ?) returning id
                """, Long.class, companyId, handoverId, memberId);
        Long documentId = jdbc.queryForObject("""
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                values (?, ?, 1, ?, '{}') returning id
                """, Long.class, companyId, handoverId, requestId);
        Long messageId = jdbc.queryForObject("""
                insert into betabot_messages
                    (company_id, handover_id, member_id, document_id, client_question_id, question, result)
                values (?, ?, ?, ?, gen_random_uuid(), '질문', 'answered') returning id
                """, Long.class, companyId, handoverId, memberId, documentId);
        jdbc.update("""
                insert into betabot_evidences (company_id, handover_id, message_id, evidence_no, question_id)
                values (?, ?, ?, 1, ?)
                """, companyId, handoverId, messageId, questionId(id));
        Long inquiryId = jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status)
                values (?, ?, ?, ?, '문의', 'waiting') returning id
                """, Long.class, companyId, handoverId, messageId, memberId);
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, inquiry_id, content)
                values (?, ?, 2, ?, '{}')
                """, companyId, handoverId, inquiryId);
    }

    @Test
    @DisplayName("LangSmith는 30초·2분 간격으로 3번 시도하고, 안 되면 나머지를 지운다")
    void givesUpTracesAfterThreeAttempts() {
        String id = create();
        close(id);
        when(traces.delete(any(), any(), any())).thenThrow(new TraceDeletionException("LANGSMITH_TIMEOUT", true, null));

        worker.runNext();
        assertEquals("waiting/1/LANGSMITH_TIMEOUT/30", job(id));
        assertThrows(BusinessException.class, () -> cases.get(owner.id(), id));
        assertFalse(worker.runNext());   // 실행 시각 전에는 다시 하지 않는다
        makeDue(id);
        worker.runNext();
        assertEquals("waiting/2/LANGSMITH_TIMEOUT/120", job(id));
        makeDue(id);
        worker.runNext();

        verify(traces, times(3)).delete(any(), any(), any());
        assertNull(repository.find(id));
    }

    @Test
    @DisplayName("다시 해도 안 되는 LangSmith 오류면 바로 나머지를 지운다")
    void skipsTracesOnPermanentError() {
        String id = create();
        close(id);
        when(traces.delete(any(), any(), any()))
                .thenThrow(new TraceDeletionException("SERVICE_UNAUTHORIZED", false, null));
        worker.runNext();
        assertNull(repository.find(id));
    }

    @Test
    @DisplayName("파일을 지우지 못하면 건을 남기고 될 때까지 다시 하며, LangSmith는 다시 부르지 않는다")
    void retriesStorageUntilDone() {
        String id = create();
        Path mine = file(id);
        close(id);
        doThrow(new UncheckedIOException(new IOException("잠긴 파일"))).when(storage).deleteCase(company, id);

        for (String expected : List.of("1/STORAGE_UNAVAILABLE/30", "2/STORAGE_UNAVAILABLE/120",
                "3/STORAGE_UNAVAILABLE/600", "4/STORAGE_UNAVAILABLE/600")) {
            makeDue(id);
            assertTrue(worker.runNext());
            assertEquals("waiting/" + expected, job(id));
            assertTrue(repository.find(id).isClosed());
            assertEquals(2, count("invitations", id));
        }
        assertTrue(Files.exists(mine));

        doCallRealMethod().when(storage).deleteCase(company, id);
        makeDue(id);
        worker.runNext();
        assertNull(repository.find(id));
        assertTrue(Files.notExists(mine));
        verify(traces, times(1)).delete(any(), any(), any());
    }

    @Test
    @DisplayName("멈춘 서버의 작업은 맡은 시간이 지난 뒤에만 이어받는다")
    void takesOverExpiredLease() {
        String id = create();
        close(id);
        var stale = jobs.claimNext(Duration.ofMinutes(5)).orElseThrow();
        assertEquals("before_approval", stale.closeReason());
        assertFalse(worker.runNext());

        jdbc.update("update jobs set lease_expires_at = now() - interval '1 second' where id = ?", stale.id());
        var current = jobs.claimNext(Duration.ofMinutes(5)).orElseThrow();
        assertFalse(jobs.finishTraces(stale, "deleted", Duration.ofMinutes(5)));
        assertFalse(jobs.retryLater(stale, Duration.ZERO, "LATE"));
        assertTrue(jobs.finishTraces(current, "deleted", Duration.ofMinutes(5)));
        jobs.release(current);

        assertTrue(worker.runNext());
        verifyNoInteractions(traces);
        assertNull(repository.find(id));
    }

    @Test
    @DisplayName("여러 서버가 함께 돌아도 건마다 한 번만 지운다")
    void concurrentWorkersShareJobs() throws Exception {
        var ids = List.of(create(), create(), create());
        ids.forEach(this::close);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 6; i++) tasks.add(pool.submit(worker::runNext));
            int done = 0;
            for (var task : tasks) if (task.get()) done++;
            while (worker.runNext()) done++;
            assertEquals(3, done);
        }
        for (String id : ids) {
            verify(traces, times(1)).delete(eq(company), eq(id), any());
            assertNull(repository.find(id));
        }
    }
}
