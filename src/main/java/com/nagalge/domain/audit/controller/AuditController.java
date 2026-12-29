package com.nagalge.domain.audit.controller;

import com.nagalge.domain.audit.service.AuditService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

/** 감사 기록 (API-060). 슈퍼어드민만 본다 */
@RestController
@Tag(name = "감사 기록")
public class AuditController {
    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    /** API-060 감사 기록 열람 */
    @Operation(operationId = "listAuditLogs", summary = "감사 기록 조회")
    @GetMapping("/api/v1/admin/audit-logs")
    public AuditService.Page list(
            @AuthenticationPrincipal String memberId,
            @RequestParam(required = false) @Positive Long companyId,
            @RequestParam(required = false) OffsetDateTime from,
            @RequestParam(required = false) OffsetDateTime to,
            @RequestParam(required = false) String action,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return auditService.list(
                memberId,
                companyId == null ? null : companyId.toString(),
                from,
                to,
                action,
                cursor,
                limit);
    }
}
