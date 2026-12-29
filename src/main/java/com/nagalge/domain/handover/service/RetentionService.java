package com.nagalge.domain.handover.service;

import com.nagalge.domain.audit.repository.AuditRepository;
import com.nagalge.domain.handover.repository.HandoverMetricRepository;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 보존 기간(1년)이 지난 감사 기록과 지표용 숫자를 지운다 (JOB-14, AUDIT-003, METRIC-003).
 * 삭제 메서드는 한 번에 한 묶음만 지운다. 묶음마다 트랜잭션이 끝나 오래 잠그지 않고, 실패해도 앞서 지운 묶음은 남는다
 */
@Service
@Transactional
@RequiredArgsConstructor
public class RetentionService {
    static final int BATCH_SIZE = 1000;

    private final AuditRepository auditRepository;
    private final HandoverMetricRepository handoverMetricRepository;

    public List<Long> findCompanyIdsWithExpiredAudits() {
        return auditRepository.findCompanyIdsWithExpired();
    }

    public List<Long> findCompanyIdsWithExpiredMetrics() {
        return handoverMetricRepository.findCompanyIdsWithExpired();
    }

    /** 지운 행 수를 돌려준다. BATCH_SIZE보다 적으면 더 지울 것이 없다 */
    public int deleteExpiredAudits(long companyId) {
        return auditRepository.deleteExpired(companyId, BATCH_SIZE);
    }

    public int deleteExpiredMetrics(long companyId) {
        return handoverMetricRepository.deleteExpired(companyId, BATCH_SIZE);
    }
}
