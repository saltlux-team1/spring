package com.nagalge.domain.evaluation.controller;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.ListResponse;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.UploadResponse;
import com.nagalge.domain.evaluation.service.GoldenSetService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin")
@Tag(name = "골든셋")
public class GoldenSetController {
    private final GoldenSetService goldenSets;

    public GoldenSetController(GoldenSetService goldenSets) {
        this.goldenSets = goldenSets;
    }

    @PostMapping(path = "/golden-set", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadGoldenSet", summary = "골든셋 올리기 (전체 교체)")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadResponse upload(
            @AuthenticationPrincipal String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestPart("file") MultipartFile file) {
        return goldenSets.upload(token, key, file);
    }

    @GetMapping("/golden-questions")
    @Operation(operationId = "listGoldenQuestions", summary = "골든셋 보기")
    public ListResponse list(
            @AuthenticationPrincipal String token,
            @Parameter(description = "용도로 좁히기 (dev / test)") @RequestParam(required = false) String purpose) {
        return goldenSets.list(token, purpose);
    }
}
