package com.nagalge.domain.knowledge.controller;

import com.nagalge.domain.knowledge.dto.MaterialDto;
import com.nagalge.domain.knowledge.service.MaterialService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/materials")
@Tag(name = "자료")
public class MaterialController {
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
            @RequestHeader("Idempotency-Key") UUID key,
            @PathVariable String handoverId,
            @RequestPart(name = "files", required = false) List<MultipartFile> files,
            @RequestPart(name = "replacesMaterialId", required = false) String replacesMaterialId) {
        return materialService.upload(token, handoverId, key, files, replacesMaterialId);
    }
}
