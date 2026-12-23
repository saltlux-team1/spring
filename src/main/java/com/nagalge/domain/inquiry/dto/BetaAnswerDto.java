package com.nagalge.domain.inquiry.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/* Spring  ←── BetaAnswerDto ──→  AI 서버 */
/* AI 서버의 베타봇 답 만들기 (IAPI-007) 요청과 응답 */
public class BetaAnswerDto {

    public record Request(Scope scope, String question, List<Turn> history) {}

    public record Scope(String companyId, String handoverId) {}

    /* 같은 대화의 앞 질문과 답 */
    public record Turn(String question, String answer) {}

    public record Response(
            String conversationId,
            String verdict,
            String answer,
            List<EvidenceRef> evidence,
            List<Conflict> conflicts,
            List<AiCall> aiCalls,
            List<ToolCall> toolCalls
    ) {
        public Response {
            evidence = evidence == null ? List.of() : evidence;
            conflicts = conflicts == null ? List.of() : conflicts;
            aiCalls = aiCalls == null ? List.of() : aiCalls;
            toolCalls = toolCalls == null ? List.of() : toolCalls;
        }
    }

    public record EvidenceRef(String kind, String id) {}

    public record Conflict(String value, List<EvidenceRef> evidence) {
        public Conflict {
            evidence = evidence == null ? List.of() : evidence;
        }
    }

    public record AiCall(
            String callRef, String purpose, String model, String promptVersion, String reasoningSetting,
            OffsetDateTime sentAt, int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens,
            BigDecimal costUsd, Integer firstTokenMs, Integer totalMs, String result, String stopReason,
            String traceId
    ) {}

    public record ToolCall(
            String callRef, String conversationId, String toolName, String targetId,
            Map<String, Object> arguments, String result, OffsetDateTime calledAt
    ) {}

    public record Error(String businessCode) {}
}
