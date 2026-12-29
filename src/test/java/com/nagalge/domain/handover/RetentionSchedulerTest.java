package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nagalge.domain.handover.service.RetentionScheduler;
import com.nagalge.domain.handover.service.RetentionService;

import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

// JOB-14 보존 기간 삭제 일정 작업
class RetentionSchedulerTest {
    private final RetentionService retentionService = mock(RetentionService.class);
    private final RetentionScheduler scheduler = new RetentionScheduler(retentionService);

    @Test
    @DisplayName("한 묶음이 꽉 차면 더 지우고, 덜 차면 다음 회사로 넘어간다")
    void repeatsUntilBatchIsNotFull() {
        when(retentionService.findCompanyIdsWithExpiredAudits()).thenReturn(List.of(1L, 2L));
        when(retentionService.deleteExpiredAudits(1L)).thenReturn(1000, 1000, 3);
        when(retentionService.deleteExpiredAudits(2L)).thenReturn(5);
        when(retentionService.findCompanyIdsWithExpiredMetrics()).thenReturn(List.of(2L));
        when(retentionService.deleteExpiredMetrics(2L)).thenReturn(1000, 0);

        scheduler.run();

        verify(retentionService, times(3)).deleteExpiredAudits(1L);
        verify(retentionService, times(1)).deleteExpiredAudits(2L);
        verify(retentionService, times(2)).deleteExpiredMetrics(2L);
    }

    @Test
    @DisplayName("한 회사가 실패해도 나머지 회사와 지표는 지운다")
    void continuesAfterCompanyFailure() {
        when(retentionService.findCompanyIdsWithExpiredAudits()).thenReturn(List.of(1L, 2L));
        when(retentionService.deleteExpiredAudits(1L)).thenThrow(new DataAccessResourceFailureException("끊김"));
        when(retentionService.findCompanyIdsWithExpiredMetrics()).thenReturn(List.of(1L));

        assertDoesNotThrow(scheduler::run);

        verify(retentionService, times(1)).deleteExpiredAudits(1L);
        verify(retentionService).deleteExpiredAudits(2L);
        verify(retentionService).deleteExpiredMetrics(1L);
    }

    @Test
    @DisplayName("감사 기록 대상을 찾지 못해도 지표는 지운다")
    void continuesAfterLookupFailure() {
        when(retentionService.findCompanyIdsWithExpiredAudits())
                .thenThrow(new DataAccessResourceFailureException("끊김"));
        when(retentionService.findCompanyIdsWithExpiredMetrics()).thenReturn(List.of(1L));

        assertDoesNotThrow(scheduler::run);

        verify(retentionService).deleteExpiredMetrics(1L);
    }

    @Test
    @DisplayName("대상이 없으면 아무것도 지우지 않는다")
    void doesNothingWithoutExpiredRows() {
        scheduler.run();

        verify(retentionService, never()).deleteExpiredAudits(anyLong());
        verify(retentionService, never()).deleteExpiredMetrics(anyLong());
    }
}
