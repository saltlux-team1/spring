package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.WorkDocumentDto.WorkDocument;
import com.nagalge.domain.document.service.WorkDocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/handovers")
@Tag(name = "작업본")
@RequiredArgsConstructor
public class WorkDocumentController {

    private final WorkDocumentService service;

    // API-029 작업본 보기
    @GetMapping("/{handoverId}/work-document")
    @Operation(operationId = "getWorkDocument", summary = "작업본 보기")
    public WorkDocument get(
            @AuthenticationPrincipal String token,   // 로그인 토큰
            @PathVariable String handoverId) {
        return service.get(token, handoverId);
    }
}