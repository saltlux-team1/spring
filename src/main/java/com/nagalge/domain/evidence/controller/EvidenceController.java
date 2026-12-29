package com.nagalge.domain.evidence.controller;

import com.nagalge.domain.evidence.dto.EvidenceDto;
import com.nagalge.domain.evidence.service.EvidenceService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.ErrorResponse;
import com.nagalge.global.response.FieldErrorDetail;
import com.nagalge.global.security.RunScope;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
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

/** 근거 찾기 (IAPI-012). AI 서버가 부르는 내부 API */
@Slf4j
@RestController
@RequestMapping("/internal/v1")
public class EvidenceController {

    private final EvidenceService evidenceService;

    public EvidenceController(EvidenceService evidenceService) {
        this.evidenceService = evidenceService;
    }

    /** IAPI-012 근거 찾기 */
    @PostMapping("/evidence-searches")
    @Operation(operationId = "findEvidence", summary = "근거 찾기")
    public EvidenceDto.FoundEvidence findEvidence(
            @AuthenticationPrincipal RunScope runScope,
            @Valid @RequestBody EvidenceDto.FindEvidence request
    ) {

        return evidenceService.findEvidence(runScope, request);
    }

    // ---- 오류 응답 (IAPI-012 명세). 이 컨트롤러에서 난 오류에만 쓴다 ----
    // 이 API 만 retryable 을 더 주므로 공통 GlobalExceptionHandler 를 고치지 않고 여기서 만든다

    /** 우리가 일부러 던진 예외 */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<EvidenceDto.Failure> handleBusiness(BusinessException e) {
        log.info("업무 예외: {}", e.getErrorCode());

        return respond(e.getErrorCode(), null);
    }

    /** 필드 검증 실패. 회사·건 ID 가 없으면 GRAPH_SCOPE_REQUIRED */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<EvidenceDto.Failure> handleInvalidField(BindException e) {
        List<FieldErrorDetail> details = e.getFieldErrors().stream()
                .map(error -> new FieldErrorDetail(error.getField(), toReason(error)))
                .toList();

        boolean scopeMissing = details.stream()
                .anyMatch(detail -> detail.field().startsWith("scope") && detail.reason().equals("required"));

        return respond(scopeMissing ? ErrorCode.GRAPH_SCOPE_REQUIRED : ErrorCode.INVALID_REQUEST, details);
    }

    /** JSON 문법이 틀렸거나 JSON 이 아닌 본문 */
    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    public ResponseEntity<EvidenceDto.Failure> handleUnreadableBody() {

        return respond(ErrorCode.INVALID_REQUEST, null);
    }

    /** 나머지 오류. 자세한 내용은 로그에만 남긴다 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<EvidenceDto.Failure> handleUnexpected(Exception e) {
        log.error("예상하지 못한 오류", e);

        return respond(ErrorCode.INTERNAL, null);
    }

    /* 저장소를 잠시 못 읽은 때만 AI 서버가 다시 시도해도 된다고 알린다 */
    private ResponseEntity<EvidenceDto.Failure> respond(ErrorCode errorCode, List<FieldErrorDetail> details) {
        boolean retryable = errorCode == ErrorCode.EVIDENCE_STORE_UNAVAILABLE;

        return ResponseEntity.status(errorCode.getStatus())
                .body(new EvidenceDto.Failure(ErrorResponse.of(errorCode, details), retryable));
    }

    /* 검사 어노테이션 이름을 명세의 이유 코드로 바꾼다 */
    private String toReason(FieldError error) {

        return switch (error.getCode()) {
            case "NotNull", "NotBlank" -> "required";
            case "Size" -> "invalid_length";
            case "Positive", "Max" -> "out_of_range";
            case null, default -> "invalid_format";
        };
    }
}
