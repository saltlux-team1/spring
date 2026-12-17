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

@RestController
@Tag(name = "감사 기록")
public class AuditController {
    private final AuditService audit;

    public AuditController(AuditService audit) {
        this.audit = audit;
    }

    @Operation(operationId = "listAuditLogs", summary = "감사 기록 조회")
    @GetMapping("/api/v1/admin/audit-logs")
    public AuditService.Page logs(
            @AuthenticationPrincipal String token,
            @RequestParam(required = false) @Positive Long companyId,
            @RequestParam(required = false) OffsetDateTime from,
            @RequestParam(required = false) OffsetDateTime to,
            @RequestParam(required = false) String action,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return audit.read(
                token,
                companyId == null ? null : companyId.toString(),
                from,
                to,
                action,
                cursor,
                limit);
    }
}
