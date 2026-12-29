package com.nagalge.domain.material.controller;

import com.nagalge.domain.material.dto.MaterialDto;
import com.nagalge.domain.material.service.MaterialService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** 자료 (API-020, 021, 023, 024, 025) */
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}")
@Tag(name = "자료")
public class MaterialController {
    private final MaterialService materialService;

    /** API-020 자료와 처리 상태 보기 */
    @GetMapping("/materials")
    @Operation(operationId = "listMaterials", summary = "자료와 처리 상태 보기")
    public MaterialDto.MaterialList list(@AuthenticationPrincipal String token, @PathVariable String handoverId) {
        return materialService.list(token, handoverId);
    }

    /** API-021 자료 올리기 */
    @PostMapping(path = "/materials", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadMaterials", summary = "자료 올리기")
    public MaterialDto.UploadResponse upload(
            @AuthenticationPrincipal String token,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IdempotencyKeys.HEADER) String key,
            @PathVariable String handoverId,
            @RequestPart(name = "files", required = false) List<MultipartFile> files,
            @RequestPart(name = "replacesMaterialId", required = false) String replacesMaterialId) {
        return materialService.upload(token, handoverId, IdempotencyKeys.parse(key), files, replacesMaterialId);
    }

    /** API-023 자료 삭제 */
    @DeleteMapping("/materials/{materialId}")
    @Operation(operationId = "deleteMaterial", summary = "자료 삭제")
    public MaterialDto.DeleteResponse delete(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @PathVariable String materialId,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IdempotencyKeys.HEADER) String key) {
        return materialService.delete(token, handoverId, materialId, IdempotencyKeys.parse(key));
    }

    /** API-024 수집 끝내기 */
    @PostMapping("/collection/finish")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(operationId = "finishCollection", summary = "수집 끝내기")
    public MaterialDto.FinishCollectionResponse finishCollection(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IdempotencyKeys.HEADER) String key) {
        return materialService.finishCollection(token, handoverId, IdempotencyKeys.parse(key));
    }

    /** API-025 실패 파일 다시 처리 */
    @PostMapping("/materials/{materialId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(operationId = "retryMaterial", summary = "실패 파일 다시 처리")
    public MaterialDto.RetryResponse retry(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @PathVariable String materialId,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IdempotencyKeys.HEADER) String key) {
        return materialService.retry(token, handoverId, materialId, IdempotencyKeys.parse(key));
    }
}
