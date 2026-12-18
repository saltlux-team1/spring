package com.nagalge.global.response;

/**
 * 올린 파일에서 문항 하나가 다른 문항과 부딪힌 이유. 문항 내용은 넣지 않는다.
 *
 * @param row  문항 번호 (파일 안에서 1부터 센다)
 * @param code 이유 코드 (예: DUPLICATE_QUESTION)
 */
public record RowErrorDetail(int row, String code) {
}
