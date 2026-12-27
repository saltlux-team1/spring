package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.ApprovalDto.Approved;
import com.nagalge.domain.document.service.ApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/approval-requests")
@Tag(name = "승인")
@RequiredArgsConstructor
public class ApprovalController {

    private final ApprovalService service;

    // API-036 승인
    @PostMapping("/{requestId}/approve")
    @Operation(operationId = "approve", summary = "승인")
    public Approved approve(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @PathVariable String requestId,
            @RequestHeader("Idempotency-Key") UUID key) {

        return service.approve(token, handoverId, requestId, key);
    }
}
