package com.nagalge.domain.evaluation.service;

/** AI 서버를 다시 부르기 전에 기다린다 (JOB-10, JOB-11) */
final class RetryWait {
    private RetryWait() {}

    /** 서버를 끄느라 중단되면 중단 표시를 되돌려 놓고 IllegalStateException을 던진다 */
    static void sleep(long waitMs) {
        if (waitMs <= 0) return;

        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
