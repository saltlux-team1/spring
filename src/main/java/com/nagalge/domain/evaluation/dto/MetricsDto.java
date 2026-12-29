package com.nagalge.domain.evaluation.dto;

import java.time.OffsetDateTime;

/** 운영 지표 API (API-059)의 응답 */
public class MetricsDto {

    /** API-059 응답. 셀 것이 없는 지표는 0이 아니라 null이다 */
    public record Metrics(
            Double approvalRate,            // 승인된 건 / 생성한 건
            Double avgWritingDays,          // 건 생성부터 최초 승인까지 일수의 평균
            Double avgRejections,           // 승인된 건의 평균 반려 수
            Double betabotResolutionRate,   // 답함 / (답함 + 모름). 업무와 무관한 질문과 오류는 뺀다
            Double betabotAccuracy,         // 가장 최근에 끝난 시험용 평가의 채점 평균 / 5
            Integer betabotP90Ms,
            Double inquiryAnswerRate,       // 답변 완료 / 보낸 문의
            OffsetDateTime computedAt
    ) {}
}
