package com.nagalge.domain.handover.controller;

import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.service.HandoverService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

/** 인수인계 건 (API-014~019) */
@RestController
@RequestMapping("/api/v1/handovers")
@Tag(name = "인수인계 건")
public class HandoverController {
    private final HandoverService handoverService;

    public HandoverController(HandoverService handoverService) {
        this.handoverService = handoverService;
    }

    /** API-014 인수인계 건 생성 */
    @PostMapping
    @Operation(operationId = "createHandover", summary = "인수인계 건 생성과 담당자 초대")
    @ResponseStatus(HttpStatus.CREATED)
    public Created create(
            @AuthenticationPrincipal String memberId,
            @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody Create body) {
        return handoverService.create(memberId, key, body);
    }

    /** API-015 인수인계 건 목록 */
    @GetMapping
    @Operation(operationId = "listHandovers", summary = "내 건 목록과 진행 상태")
    public Map<String, List<Summary>> list(
            @AuthenticationPrincipal String memberId) {
        return Map.of("items", handoverService.list(memberId));
    }

    /** API-016 건 화면 */
    @GetMapping("/{handoverId}")
    @Operation(operationId = "getHandover", summary = "건 상세 조회")
    public Detail get(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId) {
        return handoverService.get(memberId, handoverId);
    }

    /** API-017 직접 작성 전환 */
    @PostMapping("/{handoverId}/direct-write")
    @Operation(operationId = "switchToDirectWrite", summary = "상급자 직접 작성으로 전환")
    public Map<String, Object> switchToDirectWrite(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return handoverService.switchToDirectWrite(memberId, handoverId, key);
    }

    /** API-018 종료 선언 */
    @PostMapping("/{handoverId}/close-declaration")
    @Operation(operationId = "declareClose", summary = "승인된 건 종료 선언")
    public Map<String, Object> declareClose(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return handoverService.declareClose(memberId, handoverId, key);
    }

    @DeleteMapping("/{handoverId}")
    @Operation(operationId = "closeHandoverBeforeApproval", summary = "승인 전 건 종료 및 삭제")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        handoverService.delete(token, handoverId, key);
    }
}
