package com.nagalge.global.exception;

/**
 * 우리가 일부러 던지는 예외. 던지면 GlobalExceptionHandler 가 에러 응답으로 바꿔 준다.
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;

    public BusinessException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
