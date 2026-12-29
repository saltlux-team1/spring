package com.nagalge.domain.material.service;

import lombok.Getter;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpTimeoutException;

// 자료 처리 실패. code는 자료의 failure_code가 된다. 파일 내용은 넣지 않는다
@Getter
public class MaterialProcessException extends RuntimeException {
    static final String PARSE_FAILED = "PARSE_FAILED";
    static final String MASKING_FAILED = "MASKING_FAILED";
    static final String STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE";
    static final String OCR_UNAVAILABLE = "OCR_UNAVAILABLE"; // kordoc이나 글자 인식 모델을 쓸 수 없다
    static final String INTERRUPTED = "PROCESS_INTERRUPTED"; // 서버가 처리 도중 거듭 멈췄다

    private final String code;
    private final boolean retryable;

    MaterialProcessException(String code, boolean retryable) {
        super(code);
        this.code = code;
        this.retryable = retryable;
    }

    static MaterialProcessException parseFailed() {
        return new MaterialProcessException(PARSE_FAILED, false);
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
            if (given.matches("[A-Z_]{1,50}")) code = given;
            retryable = body.path("retryable").asBoolean(retryable);
        } catch (JacksonException ignored) {
            // 응답이 JSON이 아니면 상태 코드로 판단한다.
        }
        return new MaterialProcessException(code, retryable);
    }
}
