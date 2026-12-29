package com.nagalge.domain.evaluation.service;

/**
 * AI 서버 호출 실패. code 는 AI 서버 오류 코드(businessCode) 이름이다.
 * fatal 이면 문항을 바꿔도 결과가 같으므로(인증·설정·미연결) 실행 전체를 failed 로 끝낸다.
 * 아니면 그 문항만 error 로 둔다.
 */
public class EvalAiException extends RuntimeException {
    private final String code;
    private final boolean fatal;
    private final boolean retryable;

    public EvalAiException(String code, boolean fatal, boolean retryable, String detail) {
        super(code + ": " + detail);
        this.code = code;
        this.fatal = fatal;
        this.retryable = retryable;
    }

    /** 평가에 필요한 것이 아직 준비되지 않음 (지원하지 않는 검색 방식, 승인본 없음) */
    public static EvalAiException notConnected(String api) {
        return new EvalAiException("AI_PROVIDER_UNCONFIGURED", true, false, api + " 준비 안 됨");
    }

    public String code() { return code; }
    public boolean fatal() { return fatal; }
    public boolean retryable() { return retryable; }
}
