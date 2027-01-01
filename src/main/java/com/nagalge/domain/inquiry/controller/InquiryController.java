package com.nagalge.domain.inquiry.controller;

import com.nagalge.domain.inquiry.dto.InquiryDto.Inquiries;
import com.nagalge.domain.inquiry.service.InquiryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** API-048 문의함과 문의 현황 */
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/inquiries")
@Tag(name = "베타봇과 문의")
@RequiredArgsConstructor
public class InquiryController {

    private final InquiryService inquiryService;

    /** API-048 문의함과 문의 현황 (INQ-002) */
    @GetMapping
    @Operation(operationId = "listInquiries", summary = "문의함과 문의 현황")
    public Inquiries list(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId) {

        return inquiryService.list(memberId, handoverId);
    }
}
