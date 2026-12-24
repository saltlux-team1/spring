package com.nagalge.domain.knowledge.controller;

import com.nagalge.domain.knowledge.dto.EvidenceDto;
import com.nagalge.domain.knowledge.service.EvidenceService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.ErrorResponse;
import com.nagalge.global.response.FieldErrorDetail;
import com.nagalge.global.security.RunScope;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/internal/v1")
public class EvidenceController {

    private static final Logger log = LoggerFactory.getLogger(EvidenceController.class);

    private final EvidenceService evidenceService;

    public EvidenceController(EvidenceService evidenceService) {
        this.evidenceService = evidenceService;
    }

    @PostMapping("/evidence-searches")
    public ResponseEntity<EvidenceDto.Response> findEvidence(@AuthenticationPrincipal RunScope runScope,
                                                             @Valid @RequestBody EvidenceDto.Request request) {

        return ResponseEntity.ok(evidenceService.findEvidence(runScope, request));
    }

    // ---- 오류 응답 (IAPI-012 명세). 이 컨트롤러에서 난 오류에만 쓴다 ----

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<EvidenceDto.Error> handleBusiness(BusinessException e) {
        log.info("업무 예외: {}", e.getErrorCode());

        return respond(e.getErrorCode(), null);
    }

    /* 필드 검증 실패. 회사·건 ID 가 없으면 GRAPH_SCOPE_REQUIRED */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<EvidenceDto.Error> handleInvalidField(BindException e) {
        List<FieldErrorDetail> details = e.getFieldErrors().stream()
                .map(error -> new FieldErrorDetail(error.getField(), toReason(error)))
                .toList();

        boolean scopeMissing = details.stream()
                .anyMatch(detail -> detail.field().startsWith("scope") && detail.reason().equals("required"));

        return respond(scopeMissing ? ErrorCode.GRAPH_SCOPE_REQUIRED : ErrorCode.INVALID_REQUEST, details);
    }

    /* JSON 문법이 틀렸거나 JSON 이 아닌 본문 */
    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    public ResponseEntity<EvidenceDto.Error> handleUnreadableBody() {
        return respond(ErrorCode.INVALID_REQUEST, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<EvidenceDto.Error> handleUnexpected(Exception e) {
        log.error("예상하지 못한 오류", e);

        return respond(ErrorCode.INTERNAL, null);
    }

    private ResponseEntity<EvidenceDto.Error> respond(ErrorCode errorCode, List<FieldErrorDetail> details) {
        boolean retryable = errorCode == ErrorCode.EVIDENCE_STORE_UNAVAILABLE;

        return ResponseEntity.status(errorCode.getStatus())
                .body(new EvidenceDto.Error(ErrorResponse.of(errorCode, details), retryable));
    }

    private String toReason(FieldError error) {
        return switch (error.getCode()) {
            case "NotNull", "NotBlank" -> "required";
            case "Size" -> "invalid_length";
            case "Positive", "Max" -> "out_of_range";
            case null, default -> "invalid_format";
        };
    }
}
