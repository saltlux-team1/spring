package com.nagalge.domain.material.exception;

import lombok.Getter;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpTimeoutException;

/**
 * 자료 처리(JOB-02) 실패.
 * BusinessException은 화면에 에러 응답을 보낼 때 쓴다. 이 예외는 화면 요청이 아니라 뒤에서 도는 작업에서 나고,
 * MaterialProcessWorker가 받아 다시 시도할지(retryable) 실패로 저장할지(code) 정해야 해서 따로 둔다.
 * code는 자료의 failure_code가 된다. 파일 내용은 넣지 않는다.
 */
@Getter
public class MaterialProcessException extends RuntimeException {
    public static final String PARSE_FAILED = "PARSE_FAILED";
    public static final String MASKING_FAILED = "MASKING_FAILED";
    private static final String STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE";
    private static final String OCR_UNAVAILABLE = "OCR_UNAVAILABLE";
    public static final String INTERRUPTED = "PROCESS_INTERRUPTED"; // 서버가 처리 도중 거듭 멈췄다

    private final String code;
    private final boolean retryable;

    public MaterialProcessException(String code, boolean retryable) {
        super(code);
        this.code = code;
        this.retryable = retryable;
    }

    public static MaterialProcessException parseFailed() {
        return new MaterialProcessException(PARSE_FAILED, false);
    }

    // 원본 파일을 읽을 수 없다
    public static MaterialProcessException storageUnavailable() {
        return new MaterialProcessException(STORAGE_UNAVAILABLE, true);
    }

    // kordoc이나 글자 인식 모델을 쓸 수 없다
    public static MaterialProcessException ocrUnavailable() {
        return new MaterialProcessException(OCR_UNAVAILABLE, true);
    }

    public static MaterialProcessException invalidAiOutput() {
        return new MaterialProcessException("AI_OUTPUT_INVALID", true);
    }

    public static MaterialProcessException aiConnectionFailed(ResourceAccessException e) {
        boolean timeout = e.getCause() instanceof HttpTimeoutException;
        return new MaterialProcessException(timeout ? "AI_TIMEOUT" : "AI_UNAVAILABLE", true);
    }

    public static MaterialProcessException aiRejected(RestClientResponseException e, ObjectMapper json) {
        int status = e.getStatusCode().value();
        boolean retryable = status == 408 || status == 429 || status >= 500;
        String code = "AI_UNAVAILABLE";
        try {
            var body = json.readTree(e.getResponseBodyAsByteArray());
            String given = body.path("businessCode").asString("");
            if (given.matches("[A-Z_]{1,50}")) {
                code = given;
            }
            retryable = body.path("retryable").asBoolean(retryable);
        } catch (JacksonException ignored) {
            // 응답이 JSON이 아니면 상태 코드로 판단한다.
        }
        return new MaterialProcessException(code, retryable);
    }
}
