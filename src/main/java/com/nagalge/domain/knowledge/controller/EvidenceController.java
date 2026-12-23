package com.nagalge.domain.knowledge.controller;

import com.nagalge.domain.knowledge.dto.EvidenceDto;
import com.nagalge.domain.knowledge.service.EvidenceService;
import com.nagalge.global.security.RunScope;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1")
public class EvidenceController {

    private final EvidenceService evidenceService;

    public EvidenceController(EvidenceService evidenceService) {
        this.evidenceService = evidenceService;
    }

    @PostMapping("/evidence-searches")
    public ResponseEntity<EvidenceDto.Response> findEvidence(@AuthenticationPrincipal RunScope runScope,
                                                             @Valid @RequestBody EvidenceDto.Request request) {

        return ResponseEntity.ok(evidenceService.findEvidence(runScope, request));
    }
}
