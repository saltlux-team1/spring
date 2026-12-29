package com.nagalge.domain.latestitem.controller;

import com.nagalge.domain.latestitem.dto.LatestItemDto;
import com.nagalge.domain.latestitem.service.LatestItemService;
import com.nagalge.domain.material.controller.IdempotencyKeys;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 최신본 확정 (API-027, 028) */
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/latest-items")
@Tag(name = "최신본")
public class LatestItemController {
    private final LatestItemService latestItemService;

    /** API-027 최신본 확정 목록 */
    @GetMapping
    @Operation(operationId = "listLatestItems", summary = "최신본 확정 목록")
    public LatestItemDto.LatestItemList list(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId) {
        return latestItemService.list(token, handoverId);
    }

    /** API-028 최신본 확정 */
    @PostMapping("/confirm")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(operationId = "confirmLatest", summary = "최신본 확정")
    public LatestItemDto.Confirmed confirm(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @Parameter(schema = @Schema(type = "string", format = "uuid"))
            @RequestHeader(IdempotencyKeys.HEADER) String key,
            @Valid @RequestBody LatestItemDto.Confirm request) {
        return latestItemService.confirm(token, handoverId, IdempotencyKeys.parse(key), request);
    }
}
