package com.nagalge.domain.document.dto;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;

import java.time.LocalDate;
import java.util.List;

/** AI 서버의 초안 쓰기 (IAPI-004) 요청과 응답 */
public class DraftAiDto {

    /** 초안 쓰기 요청 */
    public record WriteDraft(
            Scope scope,
            List<Question> questions,
            List<ConfirmedValue> confirmedValues
    ) {}

    /** 근거를 찾을 회사와 건 */
    public record Scope(
            String companyId,
            String handoverId
    ) {}

    /** 초안을 쓸 문항 */
    public record Question(
            String questionId,
            String section,
            String name,
            boolean required
    ) {}

    /** 자료끼리 값이 달라 미리 정해 둔 값 */
    public record ConfirmedValue(
            String questionId,
            String value,
            LocalDate decidedOn,
            List<String> sourceChunkIds
    ) {}

    /** 초안 쓰기 응답 */
    public record WrittenDraft(
            String conversationId,
            List<DraftAnswer> answers,
            List<AiCall> aiCalls,
            List<ToolCall> toolCalls
    ) {
        // AI 서버가 호출 기록을 빠뜨려도 결과는 저장할 수 있게 한다
        public WrittenDraft {
            aiCalls = aiCalls == null ? List.of() : aiCalls;
            toolCalls = toolCalls == null ? List.of() : toolCalls;
        }
    }

    /** 문항 하나의 초안 */
    public record DraftAnswer(
            String questionId,
            String content,                 // 자료에서 답을 찾지 못하면 null이나 빈 글
            List<String> sourceChunkIds     // content가 비어 있으면 빈 목록
    ) {}
}
