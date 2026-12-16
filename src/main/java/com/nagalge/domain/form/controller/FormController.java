package com.nagalge.domain.form.controller;

import com.nagalge.domain.form.dto.FormDto.*;
import com.nagalge.domain.form.service.FormService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/company/form")
@Tag(name = "표준 양식")
public class FormController {
    private final FormService forms;

    public FormController(FormService forms) {
        this.forms = forms;
    }

    @GetMapping
    @Operation(operationId = "getStandardForm", summary = "최신 표준 양식 조회")
    public Response read(@CookieValue(value = "nagalge_session", required = false) String token) {
        return forms.read(token);
    }

    @PostMapping
    @Operation(operationId = "createStandardForm", summary = "표준 양식 생성")
    @ResponseStatus(HttpStatus.CREATED)
    public Response create(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Input input) {
        return forms.save(token, key, input);
    }

    @PutMapping
    @Operation(operationId = "updateStandardForm", summary = "표준 양식 새 버전 저장")
    public Response edit(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestBody @Valid Input input) {
        return forms.save(token, null, input);
    }
}
