package com.nagalge.domain.evaluation.controller;

import com.nagalge.domain.evaluation.dto.MetricsDto.Metrics;
import com.nagalge.domain.evaluation.service.MetricsService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 운영 지표 (API-059). 슈퍼어드민만 쓴다 */
@RestController
@RequiredArgsConstructor
@Tag(name = "운영 지표")
public class MetricsController {
    private final MetricsService metricsService;

    /** API-059 운영 지표 */
    @GetMapping("/api/v1/admin/metrics")
    @Operation(operationId = "getMetrics", summary = "운영 지표")
    public Metrics get(@AuthenticationPrincipal String token) {
        return metricsService.get(token);
    }
}
