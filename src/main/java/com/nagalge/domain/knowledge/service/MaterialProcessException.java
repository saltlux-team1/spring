package com.nagalge.domain.knowledge.service;

import lombok.Getter;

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
}
