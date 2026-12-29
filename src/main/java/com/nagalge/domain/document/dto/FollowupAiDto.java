package com.nagalge.domain.document.dto;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;

import java.util.List;

/** AI 서버의 보완 질문 만들기 (IAPI-005) 요청과 응답 */
public class FollowupAiDto {

    /** 보완 질문 만들기 요청 */
    public record PlanFollowups(
            Scope scope,
            List<EmptyItem> emptyItems,
            String rejectionReason,         // 반려가 아니면 null
            List<FilledItem> filledItems    // 반려가 아니면 빈 목록
    ) {}

    /** 근거를 찾을 회사와 건 */
    public record Scope(
            String companyId,
            String handoverId
    ) {}

    /** 값이 비어 있는 필수 항목 */
    public record EmptyItem(
            String workItemId,
            String questionId,
            String name
    ) {}

    /** 반려 때 이미 글이 있는 항목 */
    public record FilledItem(
            String workItemId,
            String questionId,
            String name,
            String content
    ) {}

    /** 보완 질문 만들기 응답 */
    public record PlannedFollowups(
            String conversationId,
            List<FollowupResult> results,   // 근거가 충돌한 항목은 없을 수 있다
            List<AiCall> aiCalls,
            List<ToolCall> toolCalls
    ) {
        // AI 서버가 호출 기록을 빠뜨려도 결과는 저장할 수 있게 한다
        public PlannedFollowups {
            aiCalls = aiCalls == null ? List.of() : aiCalls;
            toolCalls = toolCalls == null ? List.of() : toolCalls;
        }
    }

    /** 항목 하나를 채우거나 물어보는 결과 */
    public record FollowupResult(
            String workItemId,
            String action,                  // fill, ask
            String content,                 // ask면 null
            List<String> sourceChunkIds,    // ask면 null
            String question                 // fill이면 null
    ) {}
}
