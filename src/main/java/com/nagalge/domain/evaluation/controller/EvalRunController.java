package com.nagalge.domain.evaluation.controller;

import com.nagalge.domain.evaluation.dto.EvalRunDto.DetailResponse;
import com.nagalge.domain.evaluation.dto.EvalRunDto.ListResponse;
import com.nagalge.domain.evaluation.dto.EvalRunDto.RecordRetryResponse;
import com.nagalge.domain.evaluation.dto.EvalRunDto.RunResponse;
import com.nagalge.domain.evaluation.dto.EvalRunDto.StartRequest;
import com.nagalge.domain.evaluation.service.EvalRunService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/eval-runs")
@Tag(name = "평가")
public class EvalRunController {
    private final EvalRunService evalRunService;

    public EvalRunController(EvalRunService evalRunService) {
        this.evalRunService = evalRunService;
    }

    @GetMapping
    @Operation(operationId = "listEvalRuns", summary = "평가 결과 목록")
    public ListResponse list(@AuthenticationPrincipal String token) {
        return evalRunService.list(token);
    }

    @GetMapping("/{runId}")
    @Operation(operationId = "getEvalRun", summary = "평가 결과 보기")
    public DetailResponse get(@AuthenticationPrincipal String token, @PathVariable String runId) {
        return evalRunService.get(token, runId);
    }

    @PostMapping
    @Operation(operationId = "startEvalRun", summary = "평가 실행")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public RunResponse start(
            @AuthenticationPrincipal String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody StartRequest body) {
        return evalRunService.start(token, key, body);
    }

    @PostMapping("/{runId}/record-retry")
    @Operation(operationId = "retryEvalRecord", summary = "LangSmith 기록 다시 시도")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public RecordRetryResponse retryRecord(
            @AuthenticationPrincipal String token,
            @PathVariable String runId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return evalRunService.retryRecord(token, runId, key);
    }
}
