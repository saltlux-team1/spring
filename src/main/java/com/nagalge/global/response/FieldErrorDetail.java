package com.nagalge.global.response;

/**
 * 입력 오류가 난 칸 하나. 사용자가 입력한 값은 넣지 않는다.
 *
 * @param field  틀린 칸의 이름 (예: email)
 * @param reason 이유 코드 (예: required)
 */
public record FieldErrorDetail(String field, String reason) {
}
