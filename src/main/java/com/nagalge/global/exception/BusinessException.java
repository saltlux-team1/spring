package com.nagalge.global.exception;

import com.nagalge.global.response.FieldErrorDetail;
import com.nagalge.global.response.RowErrorDetail;

import java.util.List;

/**
 * 우리가 일부러 던지는 예외. 던지면 GlobalExceptionHandler 가 에러 응답으로 바꿔 준다.
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final List<FieldErrorDetail> errors;
    private final List<RowErrorDetail> rowErrors;
    private final List<String> items;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, null);
    }

    /** 입력 오류가 난 칸을 응답의 errors 에 같이 싣는다 */
    public BusinessException(ErrorCode errorCode, List<FieldErrorDetail> errors) {
        this(errorCode, errors, null);
    }

    /** 올린 파일에서 문항끼리 부딪힌 목록(rowErrors)까지 함께 실어 보낼 때 쓴다 */
    public BusinessException(ErrorCode errorCode, List<FieldErrorDetail> errors, List<RowErrorDetail> rowErrors) {
        this(errorCode, errors, rowErrors, null);
    }

    private BusinessException(ErrorCode errorCode, List<FieldErrorDetail> errors, List<RowErrorDetail> rowErrors,
                              List<String> items) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
        this.errors = errors;
        this.rowErrors = rowErrors;
        this.items = items;
    }

    /** 화면에 표시할 항목의 ID 목록(items)을 함께 실어 보낼 때 쓴다 */
    public static BusinessException withItems(ErrorCode errorCode, List<String> items) {
        return new BusinessException(errorCode, null, null, items);
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public List<FieldErrorDetail> getErrors() {
        return errors;
    }

    public List<RowErrorDetail> getRowErrors() {
        return rowErrors;
    }

    public List<String> getItems() {
        return items;
    }
}
