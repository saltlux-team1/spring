package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.service.FollowupAiClient.EmptyItem;
import com.nagalge.domain.document.service.FollowupAiClient.FilledItem;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupRequest;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
class FollowupJobWorkerTest {
    private static final Duration LEASE = Duration.ofMinutes(2);

    @Autowired JdbcTemplate jdbc;
    @Autowired FollowupJobRepository jobs;
    @Autowired FollowupItemRepository items;

    private final FollowupAiClient ai = mock(FollowupAiClient.class);
    private FollowupJobWorker worker;
    private long company;
    private long member;
    private long handover;

    @BeforeEach
    void setUp() {
        worker = new FollowupJobWorker(jobs, items, ai);
        company = insert("insert into companies (name, request_key) values ('Followup worker', ?) returning id",
                UUID.randomUUID());
        member = insert("insert into members (company_id, email, password_hash) values (?, ?, 'fixture') returning id",
                company, UUID.randomUUID() + "@example.test");
        handover = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, ?, 'drafting', 'processed') returning id
                """, company, UUID.randomUUID());
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id = ?", company);
        jdbc.update("delete from members where company_id = ?", company);
        jdbc.update("delete from companies where id = ?", company);
    }

    @Test
    void sendsOnlyEmptyRequiredItems() {
        long empty = item(1, "정산 담당자", true, "");
        item(2, "정산 순서", true, "월말에 정산");
        item(3, "참고 사항", false, "");
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());
        when(ai.planFollowups(any(), any())).thenReturn(response());

        var run = worker.runNext(LEASE).orElseThrow();

        FollowupRequest request = sentRequest();
        assertEquals(List.of("" + empty), request.emptyItems().stream().map(EmptyItem::workItemId).toList());
        assertNull(request.rejectionReason());
        assertTrue(request.filledItems().isEmpty());
        assertEquals(List.of(empty), run.targets().stream().map(FollowupItemRepository.Item::id).toList());
        assertEquals("running", job("status"));
    }

    @Test
    void succeedsWithoutCallingAiWhenNoRequiredItemIsEmpty() {
        item(1, "정산 순서", true, "월말에 정산");
        item(2, "참고 사항", false, "");
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());

        assertTrue(worker.runNext(LEASE).isEmpty());

        assertEquals("succeeded", job("status"));
        verifyNoInteractions(ai);
    }

    @Test
    void sendsRejectReasonAndFilledItemsEvenWhenNothingIsEmpty() {
        long filled = item(1, "정산 순서", true, "월말에 정산");
        jobs.enqueueForRejection(company, handover, rejection(1));
        when(ai.planFollowups(any(), any())).thenReturn(response());

        assertTrue(worker.runNext(LEASE).isPresent());

        FollowupRequest request = sentRequest();
        assertEquals("순서를 적어 주세요", request.rejectionReason());
        assertTrue(request.emptyItems().isEmpty());
        assertEquals(List.of("" + filled), request.filledItems().stream().map(FilledItem::workItemId).toList());
    }

    @Test
    void ignoresRejectionReplacedByNewerRequest() {
        item(1, "정산 순서", true, "월말에 정산");
        long old = rejection(1);
        rejection(2);
        jobs.enqueueForRejection(company, handover, old);

        assertTrue(worker.runNext(LEASE).isEmpty());

        assertEquals("failed", job("status"));
        verifyNoInteractions(ai);
    }

    @Test
    void stopsWhenHandoverIsNoLongerDrafting() {
        item(1, "정산 담당자", true, "");
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());
        jdbc.update("update handovers set status = 'approval_pending' where id = ?", handover);

        assertTrue(worker.runNext(LEASE).isEmpty());

        assertEquals("failed", job("status"));
        verifyNoInteractions(ai);
    }

    @Test
    void retriesTemporaryErrorButNotInvalidRequest() {
        item(1, "정산 담당자", true, "");
        jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID());
        when(ai.planFollowups(any(), any()))
                .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenThrow(new HttpClientErrorException(HttpStatus.UNPROCESSABLE_CONTENT));

        assertTrue(worker.runNext(LEASE).isEmpty());
        assertEquals("waiting", job("status"));
        assertEquals("IAPI_005_HTTP_503", job("error_code"));

        jdbc.update("update jobs set run_at = now() where handover_id = ?", handover);
        assertTrue(worker.runNext(LEASE).isEmpty());
        assertEquals("failed", job("status"));
        assertEquals("IAPI_005_HTTP_422", job("error_code"));
    }

    private FollowupRequest sentRequest() {
        var request = ArgumentCaptor.forClass(FollowupRequest.class);
        verify(ai).planFollowups(request.capture(), any());
        return request.getValue();
    }

    private FollowupResponse response() {
        return new FollowupResponse("verification", List.of(), List.of(), List.of());
    }

    private long item(int order, String name, boolean required, String content) {
        long question = insert("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', ?, ?, ?) returning id
                """, company, handover, order, name, required);
        return insert("""
                insert into work_items (company_id, handover_id, question_id, draft_content, content)
                values (?, ?, ?, ?, ?) returning id
                """, company, handover, question, content, content);
    }

    private long rejection(int requestNo) {
        return insert("""
                insert into approval_requests (company_id, handover_id, request_no, content, status,
                                               requested_by, decided_by, decided_at, reject_reason)
                values (?, ?, ?, '{}'::jsonb, 'rejected', ?, ?, now(), '순서를 적어 주세요') returning id
                """, company, handover, requestNo, member, member);
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String job(String column) {
        return jdbc.queryForObject("select " + column + " from jobs where handover_id = ?", String.class, handover);
    }
}
