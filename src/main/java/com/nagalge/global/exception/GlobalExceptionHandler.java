package com.nagalge.global.exception;

import com.nagalge.global.response.ErrorResponse;
import com.nagalge.global.response.FieldErrorDetail;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.List;

/**
 * 컨트롤러에서 난 모든 예외를 여기서 받아 ErrorResponse 로 바꾼다.
 * 그래서 컨트롤러와 서비스에는 try-catch 를 쓰지 않아도 된다.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final HttpServletRequest request;

    public GlobalExceptionHandler(HttpServletRequest request) {
        this.request = request;
    }

    /** 우리가 일부러 던진 예외 */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponse> handleBusiness(BusinessException e) {
        log.info("업무 예외: {}", e.getErrorCode());
        return respond(e.getErrorCode());
    }

    /** @Valid 검사에 걸림. 본문(JSON)과 폼 입력을 모두 받는다 */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ErrorResponse> handleBind(BindException e) {
        return respondInvalid(toDetails(e.getFieldErrors()));
    }

    /** 컨트롤러 파라미터에 직접 붙인 검사(@Min 등)에 걸림 */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleMethodValidation(HandlerMethodValidationException e) {
        List<FieldErrorDetail> details = new ArrayList<>();

        for (ParameterValidationResult result : e.getParameterValidationResults()) {
            if (result instanceof ParameterErrors bodyErrors) {
                details.addAll(toDetails(bodyErrors.getFieldErrors()));
                continue;
            }
            // 경로의 ID 가 잘못되면 404 (DEC-API-03)
            if (result.getMethodParameter().hasParameterAnnotation(PathVariable.class)) {
                return respond(ErrorCode.NOT_FOUND);
            }
            String name = result.getMethodParameter().getParameterName();
            result.getResolvableErrors().forEach(error -> {
                String[] codes = error.getCodes();
                String rule = codes == null ? null : codes[codes.length - 1];
                details.add(new FieldErrorDetail(name, toReason(rule)));
            });
        }
        return respondInvalid(details);
    }

    /** 숫자 자리에 글자를 보내는 등 타입이 안 맞음. 경로의 ID 면 404, 조회 조건이면 422 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        if (e.getParameter().hasParameterAnnotation(PathVariable.class)) {
            return respond(ErrorCode.NOT_FOUND);
        }
        return respondInvalid(List.of(new FieldErrorDetail(e.getName(), "invalid_format")));
    }

    /** 필수 조회 조건(?page= 등)이 없음 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParameter(MissingServletRequestParameterException e) {
        return respondInvalid(List.of(new FieldErrorDetail(e.getParameterName(), "required")));
    }

    /** 필수 헤더(Idempotency-Key 등)가 없음 */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e) {
        return respondInvalid(List.of(new FieldErrorDetail(e.getHeaderName(), "required")));
    }

    /** JSON 문법이 틀렸거나 JSON 이 아닌 본문을 보냄 */
    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    public ResponseEntity<ErrorResponse> handleUnreadableBody(Exception e) {
        return respond(ErrorResponse.isInternal(request) ? ErrorCode.INVALID_REQUEST : ErrorCode.VALIDATION_FAILED);
    }

    /** 없는 주소이거나, 주소는 있지만 GET/POST 같은 메서드가 다름 */
    @ExceptionHandler({NoResourceFoundException.class, HttpRequestMethodNotSupportedException.class})
    public ResponseEntity<ErrorResponse> handleNoApi(Exception e) {
        return respond(ErrorCode.NOT_FOUND);
    }

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleDenied() {
        return respond(ErrorCode.FORBIDDEN);
    }

    @ExceptionHandler(org.springframework.dao.OptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleConflict() {
        return respond(ErrorCode.ALREADY_CHANGED);
    }

    /** 위에서 처리하지 못한 나머지. 자세한 내용은 로그에만 남기고 응답에는 넣지 않는다 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception e) {
        log.error("예상하지 못한 오류", e);
        return respond(ErrorCode.INTERNAL);
    }

    private ResponseEntity<ErrorResponse> respond(ErrorCode errorCode) {
        return ResponseEntity.status(errorCode.getStatus()).body(ErrorResponse.of(request, errorCode));
    }

    private ResponseEntity<ErrorResponse> respondInvalid(List<FieldErrorDetail> details) {
        ErrorCode errorCode = toInvalidCode(details);

        return ResponseEntity.status(errorCode.getStatus()).body(ErrorResponse.of(request, errorCode, details));
    }

    /** 서버 간 API 는 회사·건이 빠진 요청과 나머지 잘못된 요청을 구분한다 */
    private ErrorCode toInvalidCode(List<FieldErrorDetail> details) {

        if (!ErrorResponse.isInternal(request)) return ErrorCode.VALIDATION_FAILED;

        boolean scopeMissing = details.stream()
                .anyMatch(detail -> detail.reason().equals("required")
                        && (detail.field().equals("scope") || detail.field().startsWith("scope.")));

        return scopeMissing ? ErrorCode.GRAPH_SCOPE_REQUIRED : ErrorCode.INVALID_REQUEST;
    }

    private List<FieldErrorDetail> toDetails(List<FieldError> fieldErrors) {
        return fieldErrors.stream()
                .map(error -> new FieldErrorDetail(error.getField(), toReason(error.getCode())))
                .toList();
    }

    /** 검사 어노테이션 이름을 이유 코드로 바꾼다 */
    private String toReason(String rule) {
        if (rule == null) {
            return "invalid_format";
        }
        return switch (rule) {
            case "NotNull", "NotBlank", "NotEmpty" -> "required";
            case "Size" -> "invalid_length";
            case "Min", "Max", "Positive", "PositiveOrZero" -> "out_of_range";
            default -> "invalid_format";
        };
    }
}
