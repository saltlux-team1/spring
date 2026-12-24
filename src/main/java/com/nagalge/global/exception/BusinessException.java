package com.nagalge.global.exception;

import com.nagalge.global.response.FieldErrorDetail;

import java.util.List;

/**
 * 우리가 일부러 던지는 예외. 던지면 GlobalExceptionHandler 가 에러 응답으로 바꿔 준다.
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final List<FieldErrorDetail> errors;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, null);
    }

    /** 입력 오류가 난 칸을 응답의 errors 에 같이 싣는다 */
    public BusinessException(ErrorCode errorCode, List<FieldErrorDetail> errors) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
        this.errors = errors;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public List<FieldErrorDetail> getErrors() {
        return errors;
    }
}
