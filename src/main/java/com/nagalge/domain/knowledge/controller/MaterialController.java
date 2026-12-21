package com.nagalge.domain.knowledge.controller;

import com.nagalge.domain.knowledge.dto.MaterialDto;
import com.nagalge.domain.knowledge.service.MaterialService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.FieldErrorDetail;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/materials")
@Tag(name = "자료")
public class MaterialController {
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    private final MaterialService materialService;

    // API-020 자료와 처리 상태 보기
    @GetMapping
    @Operation(operationId = "listMaterials", summary = "자료와 처리 상태 보기")
    public MaterialDto.MaterialList list(@AuthenticationPrincipal String token, @PathVariable String handoverId) {
        return materialService.list(token, handoverId);
    }

    // API-021 자료 올리기
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadMaterials", summary = "자료 올리기")
    public MaterialDto.UploadResponse upload(
            @AuthenticationPrincipal String token,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IDEMPOTENCY_KEY) String key,
            @PathVariable String handoverId,
            @RequestPart(name = "files", required = false) List<MultipartFile> files,
            @RequestPart(name = "replacesMaterialId", required = false) String replacesMaterialId) {
        String value = key.strip();
        if (!UUID_FORMAT.matcher(value).matches()) {
            String reason = value.isEmpty() ? "required" : "invalid_format";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, List.of(new FieldErrorDetail(IDEMPOTENCY_KEY, reason)));
        }
        return materialService.upload(token, handoverId, UUID.fromString(value), files, replacesMaterialId);
    }
}
