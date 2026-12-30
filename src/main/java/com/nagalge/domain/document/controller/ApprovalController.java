package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.ApprovalDto.Approved;
import com.nagalge.domain.document.dto.ApprovalDto.CurrentRequest;
import com.nagalge.domain.document.dto.ApprovalDto.Requested;
import com.nagalge.domain.document.service.ApprovalRequestService;
import com.nagalge.domain.document.service.ApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/approval-requests")
@Tag(name = "승인")
@RequiredArgsConstructor
public class ApprovalController {

    private final ApprovalService approvalService;
    private final ApprovalRequestService approvalRequestService;

    /** API-033 승인 요청 */
    @PostMapping
    @Operation(operationId = "requestApproval", summary = "승인 요청")
    public ResponseEntity<Requested> request(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {

        Requested requested = approvalRequestService.request(token, handoverId, key);

        // 새로 만들었으면 201, 이미 요청 중이면 200
        HttpStatus status = requested.notice() == null ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(requested);
    }

    /** API-034 승인 요청본 보기 */
    @GetMapping("/current")
    @Operation(operationId = "getCurrentApprovalRequest", summary = "승인 요청본 보기")
    public CurrentRequest getCurrent(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId) {

        return approvalRequestService.getCurrent(memberId, handoverId);
    }

    /** API-036 승인 */
    @PostMapping("/{requestId}/approve")
    @Operation(operationId = "approve", summary = "승인")
    public Approved approve(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @PathVariable String requestId,
            @RequestHeader("Idempotency-Key") UUID key) {

        return approvalService.approve(token, handoverId, requestId, key);
    }
}
