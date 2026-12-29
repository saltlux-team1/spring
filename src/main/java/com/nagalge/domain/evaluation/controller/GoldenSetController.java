package com.nagalge.domain.evaluation.controller;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.EditRequest;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.EditResponse;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.ListResponse;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.UploadResponse;
import com.nagalge.domain.evaluation.service.GoldenSetService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.media.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** 골든셋 관리 (API-051~054). 슈퍼어드민만 쓴다 */
@RestController
@RequestMapping("/api/v1/admin")
@Tag(name = "골든셋")
public class GoldenSetController {
    private final GoldenSetService goldenSetService;

    public GoldenSetController(GoldenSetService goldenSetService) {
        this.goldenSetService = goldenSetService;
    }

    /** API-051 골든셋 올리기 (전체 교체) */
    @PostMapping(path = "/golden-set", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadGoldenSet", summary = "골든셋 올리기 (전체 교체)")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadResponse upload(
            @AuthenticationPrincipal String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestPart("file") MultipartFile file) {
        return goldenSetService.upload(token, key, file);
    }

    /** API-052 골든셋 보기 */
    @GetMapping("/golden-questions")
    @Operation(operationId = "listGoldenQuestions", summary = "골든셋 보기")
    public ListResponse list(
            @AuthenticationPrincipal String token,
            @Parameter(description = "용도로 좁히기 (dev / test)") @RequestParam(required = false) String purpose) {
        return goldenSetService.list(token, purpose);
    }

    /** API-053 골든셋 문항 고치기 */
    @PutMapping("/golden-questions/{goldenQuestionId}")
    @Operation(operationId = "updateGoldenQuestion", summary = "골든셋 문항 고치기",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = EditRequest.class))))
    public EditResponse update(
            @AuthenticationPrincipal String token,
            @PathVariable String goldenQuestionId,
            @RequestBody JsonNode body) {
        return goldenSetService.update(token, goldenQuestionId, body);
    }

    /** API-054 골든셋 문항 삭제 */
    @DeleteMapping("/golden-questions/{goldenQuestionId}")
    @Operation(operationId = "deleteGoldenQuestion", summary = "골든셋 문항 삭제")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal String token, @PathVariable String goldenQuestionId) {
        goldenSetService.delete(token, goldenQuestionId);
    }
}
