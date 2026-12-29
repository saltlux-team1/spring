package com.nagalge.domain.handover.service;

import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * JOB-13 기한 종료. 선언한 종료일이나 1개월 기한이 된 건을 종료하고 삭제 작업(JOB-09)을 접수한다.
 * 접근은 이 작업과 상관없이 종료일이 되는 순간 끝난다 (Handover.active)
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DueCloseScheduler {
    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final HandoverService handoverService;

    // 건마다 따로 저장한다. 실패한 건은 그대로 남아 다음 회차에서 다시 처리한다 (DEC-019)
    @Scheduled(fixedDelayString = "${nagalge.close.due-interval:30s}")
    public void run() {
        for (long handoverId : handoverRepository.findDueIds(sessions.now())) {
            try {
                close(handoverId);
            } catch (RuntimeException e) {
                // 오류 문구에 건 내용이 섞일 수 있어 종류만 남긴다
                log.error("종료일이 된 건을 종료하지 못해 다음 회차에 다시 할게요: handoverId={}, code={}, {}",
                        handoverId, toErrorCode(e), e.getClass().getName());
            }
        }
    }

    private void close(long handoverId) {
        if (handoverService.closeDue(handoverId)) {
            log.info("종료일이 된 건을 종료했어요: handoverId={}", handoverId);
        }
    }

    private static String toErrorCode(RuntimeException e) {
        return e instanceof BusinessException business ? business.getErrorCode().name() : "STORAGE_UNAVAILABLE";
    }
}
