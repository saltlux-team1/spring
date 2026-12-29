package com.nagalge.global.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.log.TraceIdFilter;
import org.slf4j.MDC;

import java.util.List;

/**
 * 모든 에러 응답의 모양.
 *
 * @param statusCode   HTTP 상태 코드
 * @param businessCode 에러코드 이름
 * @param message      화면에 보여줄 문구
 * @param traceId      로그에서 이 요청을 찾을 때 쓰는 값
 * @param errors       입력 오류가 난 칸 목록. 없으면 응답에서 빠진다
 * @param rowErrors    올린 파일에서 문항끼리 부딪힌 목록(중복 질문 등). 없으면 응답에서 빠진다
 * @param items        화면에 표시할 항목의 ID 목록(고르지 않은 최신본 항목). 없으면 응답에서 빠진다
 */
public record ErrorResponse(
        int statusCode,
        String businessCode,
        String message,
        String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldErrorDetail> errors,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<RowErrorDetail> rowErrors,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> items
) {

    public static ErrorResponse of(ErrorCode errorCode) {
        return of(errorCode, null);
    }

    public static ErrorResponse of(ErrorCode errorCode, List<FieldErrorDetail> errors) {
        return of(errorCode, errors, null);
    }

    public static ErrorResponse of(ErrorCode errorCode, List<FieldErrorDetail> errors,
                                   List<RowErrorDetail> rowErrors) {
        return of(errorCode, errors, rowErrors, null);
    }

    public static ErrorResponse of(ErrorCode errorCode, List<FieldErrorDetail> errors,
                                   List<RowErrorDetail> rowErrors, List<String> items) {
        return new ErrorResponse(
                errorCode.getStatus().value(),
                errorCode.name(),
                errorCode.getMessage(),
                MDC.get(TraceIdFilter.TRACE_ID),
                errors,
                rowErrors,
                items
        );
    }
}
