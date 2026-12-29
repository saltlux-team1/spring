package com.nagalge.domain.handover.service;

/** IAPI-011 실패. code는 AI 서버의 businessCode를 그대로 쓴다 */
public class TraceDeletionException extends RuntimeException {
    private final String code;
    private final boolean retryable;

    public TraceDeletionException(String code, boolean retryable, Throwable cause) {
        super(code, cause);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}
