package com.nagalge.domain.handover.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.LongToIntFunction;
import java.util.function.Supplier;

/** JOB-14 보존 기간 삭제. 하루 한 번 1년 지난 감사 기록과 지표용 숫자를 회사별로 지운다 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetentionScheduler {
    private final RetentionService retentionService;

    @Scheduled(cron = "${nagalge.retention.cron:0 0 4 * * *}", zone = "Asia/Seoul")
    public void run() {
        deleteExpired("감사 기록", retentionService::findCompanyIdsWithExpiredAudits,
                retentionService::deleteExpiredAudits);
        deleteExpired("지표", retentionService::findCompanyIdsWithExpiredMetrics,
                retentionService::deleteExpiredMetrics);
    }

    private void deleteExpired(String target, Supplier<List<Long>> findCompanyIds, LongToIntFunction deleteBatch) {
        List<Long> companyIds;
        try {
            companyIds = findCompanyIds.get();
        } catch (RuntimeException e) {
            logFailure(target, null, e);
            return;
        }

        for (Long companyId : companyIds) {
            deleteCompany(target, companyId, deleteBatch);
        }
    }

    // 한 회사가 실패해도 다음 회사로 넘어간다. 남은 행은 다음 회차에서 다시 지운다 (DEC-019)
    private void deleteCompany(String target, long companyId, LongToIntFunction deleteBatch) {
        int total = 0;
        try {
            int deleted;
            do {
                deleted = deleteBatch.applyAsInt(companyId);
                total += deleted;
            } while (deleted == RetentionService.BATCH_SIZE);
        } catch (RuntimeException e) {
            logFailure(target, companyId, e);
        }
        if (total > 0) {
            log.info("보존 기간이 지난 {}을(를) 지웠어요: companyId={}, count={}", target, companyId, total);
        }
    }

    // 오류 문구에 저장된 값이 섞일 수 있어 종류만 남긴다
    private void logFailure(String target, Long companyId, RuntimeException e) {
        log.error("보존 기간이 지난 {}을(를) 지우지 못해 다음 회차에 다시 할게요: companyId={}, code=STORAGE_UNAVAILABLE, {}",
                target, companyId, e.getClass().getName());
    }
}
