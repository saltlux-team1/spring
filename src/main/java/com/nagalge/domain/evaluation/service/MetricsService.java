package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.MetricsDto.Metrics;
import com.nagalge.domain.evaluation.repository.MetricsRepository;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 운영 지표 (API-059) */
@Service
@Transactional
@RequiredArgsConstructor
public class MetricsService {
    private static final String SUPER_ADMIN = "super_admin";

    private final Sessions sessions;
    private final MetricsRepository metricsRepository;

    /** API-059 운영 지표 (METRIC-002). 회사 관리자도 자기 회사 지표를 볼 수 없다 */
    public Metrics get(String token) {
        sessions.current(token).require(SUPER_ADMIN);

        MetricsRepository.HandoverTotals totals = metricsRepository.findHandoverTotals();
        return new Metrics(
                totals.getApprovalRate(),
                totals.getAvgWritingDays(),
                totals.getAvgRejections(),
                totals.getBetabotResolutionRate(),
                metricsRepository.findLatestTestAccuracy(),
                totals.getBetabotP90Ms(),
                totals.getInquiryAnswerRate(),
                sessions.now());
    }
}
