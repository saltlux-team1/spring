package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.WorkDocumentDto.UpdateItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.UpdatedItem;
import com.nagalge.domain.document.dto.WorkDocumentDto.WorkDocument;
import com.nagalge.domain.document.service.WorkDocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** API-029 작업본 보기, API-030 작업본 항목 고치기 */
@RestController
@RequestMapping("/api/v1/handovers")
@Tag(name = "작업본")
@RequiredArgsConstructor
public class WorkDocumentController {

    private final WorkDocumentService workDocumentService;

    /** API-029 작업본 보기 (WORK-001) */
    @GetMapping("/{handoverId}/work-document")
    @Operation(operationId = "getWorkDocument", summary = "작업본 보기")
    public WorkDocument get(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId
    ) {
        return workDocumentService.get(token, handoverId);
    }

    /** API-030 작업본 항목 고치기·더 쓰기 (WORK-002) */
    @PutMapping("/{handoverId}/work-items/{workItemId}")
    @Operation(operationId = "updateWorkItem", summary = "작업본 항목 고치기·더 쓰기")
    public UpdatedItem update(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @PathVariable String workItemId,
            @RequestBody @Valid UpdateItem body
    ) {
        return workDocumentService.update(token, handoverId, workItemId, body);
    }
}