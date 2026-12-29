package com.nagalge.domain.form.controller;

import com.nagalge.domain.form.dto.FormDto.*;
import com.nagalge.domain.form.service.FormService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

/** 표준 양식 (API-011~013) */
@RestController
@RequestMapping("/api/v1/company/form")
@Tag(name = "표준 양식")
public class FormController {
    private final FormService formService;

    public FormController(FormService formService) {
        this.formService = formService;
    }

    /** API-011 표준 양식 보기 */
    @GetMapping
    @Operation(operationId = "getStandardForm", summary = "최신 표준 양식 조회")
    public Response get(@AuthenticationPrincipal String memberId) {
        return formService.get(memberId);
    }

    /** API-012 표준 양식 만들기 */
    @PostMapping
    @Operation(operationId = "createStandardForm", summary = "표준 양식 생성")
    @ResponseStatus(HttpStatus.CREATED)
    public Response create(
            @AuthenticationPrincipal String memberId,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Input input) {
        return formService.create(memberId, key, input);
    }

    /** API-013 표준 양식 고치기 (새 버전) */
    @PutMapping
    @Operation(operationId = "updateStandardForm", summary = "표준 양식 새 버전 저장")
    public Response update(
            @AuthenticationPrincipal String memberId,
            @RequestBody @Valid Input input) {
        return formService.update(memberId, input);
    }
}
