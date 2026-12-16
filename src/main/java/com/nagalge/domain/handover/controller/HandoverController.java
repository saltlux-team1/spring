package com.nagalge.domain.handover.controller;

import com.nagalge.domain.handover.dto.HandoverDto.*;
import com.nagalge.domain.handover.service.HandoverService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/handovers")
@Tag(name = "인수인계 건")
public class HandoverController {
    private final HandoverService service;

    public HandoverController(HandoverService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(operationId = "createHandover", summary = "인수인계 건 생성과 담당자 초대")
    @ResponseStatus(HttpStatus.CREATED)
    public Created create(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody Create body) {
        return service.create(token, key, body);
    }

    @GetMapping
    @Operation(operationId = "listHandovers", summary = "내 건 목록과 진행 상태")
    public Map<String, List<Summary>> list(
            @CookieValue(value = "nagalge_session", required = false) String token) {
        return Map.of("items", service.list(token));
    }

    @GetMapping("/{handoverId}")
    @Operation(operationId = "getHandover", summary = "건 상세 조회")
    public Detail detail(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String handoverId) {
        return service.detail(token, handoverId);
    }

    @PostMapping("/{handoverId}/direct-write")
    @Operation(operationId = "switchToDirectWrite", summary = "상급자 직접 작성으로 전환")
    public Map<String, Object> direct(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return service.change(token, handoverId, key, true);
    }

    @PostMapping("/{handoverId}/close-declaration")
    @Operation(operationId = "declareClose", summary = "승인된 건 종료 선언")
    public Map<String, Object> declare(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return service.change(token, handoverId, key, false);
    }

    @DeleteMapping("/{handoverId}")
    @Operation(operationId = "closeHandoverBeforeApproval", summary = "승인 전 건 종료 및 삭제")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String handoverId,
            @RequestHeader("Idempotency-Key") UUID key) {
        service.delete(token, handoverId, key);
    }
}
