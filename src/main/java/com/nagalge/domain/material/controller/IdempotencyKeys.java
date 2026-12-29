package com.nagalge.domain.material.controller;

import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.FieldErrorDetail;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** 자료와 최신본 API가 받는 Idempotency-Key 헤더를 검사한다 (DEC-API-06) */
public final class IdempotencyKeys {
    public static final String HEADER = "Idempotency-Key";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    private IdempotencyKeys() {}

    // UUID.fromString은 1-1-1-1-1처럼 짧은 값도 받아 주므로 형식을 먼저 검사한다
    public static UUID parse(String key) {
        String value = key.strip();
        if (!UUID_FORMAT.matcher(value).matches()) {
            String reason = value.isEmpty() ? "required" : "invalid_format";
            throw new BusinessException(
                    ErrorCode.VALIDATION_FAILED, List.of(new FieldErrorDetail(HEADER, reason)));
        }

        return UUID.fromString(value);
    }
}
