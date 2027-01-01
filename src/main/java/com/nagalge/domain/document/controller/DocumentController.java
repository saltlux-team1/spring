package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.service.DocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** API-039 최신 승인본 보기 */
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/document")
@Tag(name = "인수인계서와 패키지")
@RequiredArgsConstructor
public class DocumentController {

    private final DocumentService documentService;

    /** API-039 최신 승인본 보기 (DOC-002) */
    @GetMapping
    @Operation(operationId = "getDocument", summary = "최신 승인본 보기")
    public Document get(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId) {

        return documentService.get(memberId, handoverId);
    }
}
