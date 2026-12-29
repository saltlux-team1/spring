package com.nagalge.domain.inquiry.controller;

import com.nagalge.domain.inquiry.dto.BetabotDto.*;
import com.nagalge.domain.inquiry.service.BetabotService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 베타봇 대화 보기 (API-044)와 묻기 (API-045) */
@RestController
@RequestMapping("/api/v1/handovers")
@Tag(name = "베타봇과 문의")
public class BetabotController {
    private final BetabotService betabotService;

    public BetabotController(BetabotService betabotService) {
        this.betabotService = betabotService;
    }

    /** API-044 베타봇 대화 보기 */
    @GetMapping("/{handoverId}/betabot/messages")
    @Operation(operationId = "listBetabotMessages", summary = "베타봇 대화 보기")
    public Messages list(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId
    ) {

        return betabotService.list(token, handoverId);
    }

    /** API-045 베타봇에 묻기 */
    @PostMapping("/{handoverId}/betabot/messages")
    @Operation(operationId = "askBetabot", summary = "베타봇에 묻기")
    @ResponseStatus(HttpStatus.CREATED)
    public Answer ask(
            @AuthenticationPrincipal String token,
            @PathVariable String handoverId,
            @Valid @RequestBody Ask body
    ) {

        return betabotService.ask(token, handoverId, body);
    }
}
