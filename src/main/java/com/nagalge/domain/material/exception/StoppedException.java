package com.nagalge.domain.material.exception;

/**
 * 건이 종료됐거나 다른 서버가 작업을 이어받아 자료 처리(JOB-02)를 멈춘다.
 * 실패가 아니라서 다시 시도하거나 실패로 저장하면 안 된다. MaterialProcessException과 구분하려고 따로 둔다.
 */
public class StoppedException extends RuntimeException {}
