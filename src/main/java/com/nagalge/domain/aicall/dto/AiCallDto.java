package com.nagalge.domain.aicall.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * AI 서버가 응답에 담아 보내는 호출 기록. AI 서버의 app/schemas/common.py 와 필드가 같아야 한다.
 * 베타봇, 초안처럼 AI 서버를 부르는 기능이 응답 DTO 에 함께 쓴다.
 */
public class AiCallDto {

    /** 외부 모델 호출 한 번의 기록 (TBL-030). 토큰, 비용, 시간만 있고 질문과 답의 원문은 없다 */
    public record AiCall(
            String callRef,
            String purpose,
            String model,
            String promptVersion,
            String reasoningSetting,
            OffsetDateTime sentAt,
            int inputTokens,
            int outputTokens,
            int cacheReadTokens,
            int cacheWriteTokens,
            BigDecimal costUsd,
            Integer firstTokenMs,       // AI 서버가 재지 않았으면 null
            Integer totalMs,
            String result,
            String stopReason,          // 모델이 멈춘 이유를 주지 않으면 null
            String traceId
    ) {}

    /** 봇이 도구를 한 번 쓴 기록 (TBL-031) */
    public record ToolCall(
            String callRef,             // 이 도구를 부른 AiCall 의 callRef
            String conversationId,
            String toolName,
            String targetId,            // 찾은 근거가 없으면 null
            Map<String, Object> arguments,
            String result,
            OffsetDateTime calledAt
    ) {}
}
