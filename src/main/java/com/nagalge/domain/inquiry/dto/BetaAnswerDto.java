package com.nagalge.domain.inquiry.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** AI 서버의 베타봇 답 만들기 (IAPI-007) 요청과 응답. Spring  ←── BetaAnswerDto ──→  AI 서버 */
public class BetaAnswerDto {

    /** 답 만들기 요청 */
    public record CreateAnswer(
            Scope scope,
            String question,
            List<Turn> history          // 앞 대화가 없으면 빈 목록
    ) {}

    /** 근거를 찾을 회사와 건. AI 서버는 이 범위의 근거만 찾는다 */
    public record Scope(
            String companyId,
            String handoverId
    ) {}

    /** 같은 대화의 앞 질문과 답 */
    public record Turn(
            String question,
            String answer
    ) {}

    /** 답 만들기 응답. 답과 함께 AI 호출 기록도 받아 저장한다 */
    public record CreatedAnswer(
            String conversationId,
            String verdict,             // answered, unknown, out_of_scope
            String answer,              // 모름이나 업무 밖이면 null
            List<EvidenceRef> evidence,
            List<Conflict> conflicts,
            List<AiCall> aiCalls,
            List<ToolCall> toolCalls
    ) {
        // AI 서버가 목록을 빠뜨려도 뒤에서 null 을 확인하지 않게 한다
        public CreatedAnswer {
            evidence = evidence == null ? List.of() : evidence;
            conflicts = conflicts == null ? List.of() : conflicts;
            aiCalls = aiCalls == null ? List.of() : aiCalls;
            toolCalls = toolCalls == null ? List.of() : toolCalls;
        }
    }

    /** 답에 쓴 근거. kind 는 chunk(자료 조각)나 approved_item(승인본 항목)이다 */
    public record EvidenceRef(
            String kind,
            String id
    ) {}

    /** 근거끼리 값이 다를 때, 답에 쓰지 않은 다른 값 */
    public record Conflict(
            String value,
            List<EvidenceRef> evidence
    ) {
        public Conflict {
            evidence = evidence == null ? List.of() : evidence;
        }
    }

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

    /** AI 서버의 오류 응답. 화면용 오류로 바꿀 때 쓰는 코드만 읽는다 */
    public record Failure(String businessCode) {}
}
