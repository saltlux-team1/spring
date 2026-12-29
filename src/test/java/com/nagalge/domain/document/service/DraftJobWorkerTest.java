package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.DraftAiDto.ConfirmedValue;
import com.nagalge.domain.document.dto.DraftAiDto.Question;
import com.nagalge.domain.document.dto.DraftAiDto.Scope;
import com.nagalge.domain.document.dto.DraftAiDto.WriteDraft;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.service.DraftJobWorker.DraftInput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
class DraftJobWorkerTest {
    private static final Duration LEASE = Duration.ofMinutes(2);

    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired DraftJobRepository draftJobRepository;
    @Autowired ObjectMapper objectMapper;

    private final DraftAiClient draftAiClient = mock(DraftAiClient.class);
    private DraftJobWorker draftJobWorker;
    private long company;
    private long handover;

    @BeforeEach
    void setUp() {
        draftJobWorker = new DraftJobWorker(draftJobRepository, objectMapper, draftAiClient);
        company = insert("insert into companies (name, request_key) values ('Draft worker', ?) returning id",
                UUID.randomUUID());
        handover = insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, ?, 'drafting', 'processed') returning id
                """, company, UUID.randomUUID());
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("delete from handovers where company_id = ?", company);
        jdbcTemplate.update("delete from companies where id = ?", company);
    }

    @Test
    @DisplayName("등록할 때 저장한 문항과 확정 값을 그대로 AI에 보낸다")
    void sendsSavedInput() {
        var question = new Question("801", "업무", "정산일", true);
        var confirmedValue = new ConfirmedValue("801", "매월 25일", LocalDate.of(2026, 12, 1), List.of("31"));
        enqueue(new DraftInput(List.of(question), List.of(confirmedValue)));
        var response = new WrittenDraft("verification", List.of(), List.of(), List.of());
        when(draftAiClient.writeDraft(any(), any())).thenReturn(response);

        var run = draftJobWorker.runNext(LEASE).orElseThrow(
                () -> new AssertionError(job("status") + " " + job("error_code")));

        assertSame(response, run.response());
        assertEquals("running", job("status"));
        verify(draftAiClient).writeDraft(
                new WriteDraft(
                        new Scope(Long.toString(company), Long.toString(handover)),
                        List.of(question),
                        List.of(confirmedValue)),
                "draft-" + run.job().id() + "-1");
    }

    @Test
    @DisplayName("건이 작성 중이 아니면 AI를 부르지 않고 실패로 마친다")
    void stopsWhenHandoverIsNoLongerDrafting() {
        enqueue(new DraftInput(List.of(), List.of()));
        jdbcTemplate.update("update handovers set status = 'approval_pending' where id = ?", handover);

        assertTrue(draftJobWorker.runNext(LEASE).isEmpty());

        assertEquals("failed", job("status"));
        assertEquals("DRAFT_INPUT_UNAVAILABLE", job("error_code"));
        verifyNoInteractions(draftAiClient);
    }

    @Test
    @DisplayName("저장된 입력을 읽을 수 없으면 AI를 부르지 않고 실패로 마친다")
    void stopsWhenInputIsInvalid() {
        enqueue(Map.of("questions", List.of(), "confirmedValues", List.of(Map.of("decidedOn", "날짜 아님"))));

        assertTrue(draftJobWorker.runNext(LEASE).isEmpty());

        assertEquals("failed", job("status"));
        assertEquals("DRAFT_INPUT_INVALID", job("error_code"));
        verifyNoInteractions(draftAiClient);
    }

    @Test
    @DisplayName("일시 오류면 다시 기다리고, 잘못된 요청이면 실패로 마친다")
    void retriesTemporaryErrorButNotInvalidRequest() {
        enqueue(new DraftInput(List.of(), List.of()));
        when(draftAiClient.writeDraft(any(), any()))
                .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenThrow(new HttpClientErrorException(HttpStatus.UNPROCESSABLE_CONTENT));

        assertTrue(draftJobWorker.runNext(LEASE).isEmpty());
        assertEquals("waiting", job("status"));
        assertEquals("IAPI_004_HTTP_503", job("error_code"));

        jdbcTemplate.update("update jobs set run_at = now() where handover_id = ?", handover);
        assertTrue(draftJobWorker.runNext(LEASE).isEmpty());
        assertEquals("failed", job("status"));
        assertEquals("IAPI_004_HTTP_422", job("error_code"));
    }

    @Test
    @DisplayName("AI 서버에 연결하지 못하면 다시 기다린다")
    void retriesWhenAiServerIsUnreachable() {
        enqueue(new DraftInput(List.of(), List.of()));
        when(draftAiClient.writeDraft(any(), any())).thenThrow(new ResourceAccessException("connect"));

        assertTrue(draftJobWorker.runNext(LEASE).isEmpty());

        assertEquals("waiting", job("status"));
        assertEquals("IAPI_004_UNAVAILABLE", job("error_code"));
    }

    private void enqueue(Object input) {
        assertTrue(draftJobRepository.enqueue(company, handover, UUID.randomUUID(), objectMapper.valueToTree(input)));
    }

    private long insert(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Long.class, args);
    }

    private String job(String column) {
        return jdbcTemplate.queryForObject(
                "select " + column + " from jobs where handover_id = ?", String.class, handover);
    }
}
