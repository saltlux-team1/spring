package com.nagalge.global.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.log.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;

import java.util.List;

/**
 * 모든 에러 응답의 모양.
 *
 * @param statusCode   HTTP 상태 코드
 * @param businessCode 에러코드 이름
 * @param message      화면에 보여줄 문구
 * @param traceId      로그에서 이 요청을 찾을 때 쓰는 값
 * @param retryable    다시 시도하면 될 수 있는지. 서버 간 API(/internal)에만 넣는다
 * @param errors       입력 오류가 난 칸 목록. 없으면 응답에서 빠진다
 */
public record ErrorResponse(
        int statusCode,
        String businessCode,
        String message,
        String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean retryable,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldErrorDetail> errors
) {

    public static ErrorResponse of(HttpServletRequest request, ErrorCode errorCode) {
        return of(request, errorCode, null);
    }

    public static ErrorResponse of(
            HttpServletRequest request,
            ErrorCode errorCode,
            List<FieldErrorDetail> errors
    ) {
        // AI 서버의 기준과 같다. 저장소를 잠시 못 읽은 때만 다시 시도할 수 있다
        Boolean retryable = isInternal(request) ? errorCode == ErrorCode.EVIDENCE_STORE_UNAVAILABLE : null;

        return new ErrorResponse(
                errorCode.getStatus().value(),
                errorCode.name(),
                errorCode.getMessage(),
                MDC.get(TraceIdFilter.TRACE_ID),
                retryable,
                errors
        );
    }

    /* 서버 간 API 요청인지 */
    public static boolean isInternal(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/internal/");
    }
}
