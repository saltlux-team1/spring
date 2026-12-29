package com.nagalge.domain.aicall.repository;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** AI 호출 기록 (TBL-030)과 도구 호출 기록 (TBL-031). AI 서버를 부르는 모든 기능이 같이 쓰고, 쌓기만 한다 */
@Repository
public class AiCallRepository {
    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public AiCallRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
    }

    /**
     * AI 서버를 한 번 부르고 받은 기록을 모두 저장한다.
     * 결과를 저장하는 트랜잭션 안에서 불러야 결과만 남고 기록이 빠지는 일이 없다.
     *
     * @param messageId 이 호출로 답한 베타봇 대화. 베타봇이 아니면 null
     * @param aiCalls   모델 호출 기록. 없으면 빈 목록
     * @param toolCalls 도구 호출 기록. 없으면 빈 목록
     */
    public void save(
            Long companyId,
            Long handoverId,
            Long messageId,
            List<AiCall> aiCalls,
            List<ToolCall> toolCalls
    ) {
        // 도구 호출은 자기를 부른 AI 호출의 ID 가 필요해 AI 호출을 먼저 저장한다
        Map<String, Long> aiCallIds = saveAiCalls(companyId, handoverId, messageId, aiCalls);
        saveToolCalls(companyId, handoverId, aiCallIds, toolCalls);
    }

    /* 저장한 행의 ID 를 callRef 로 찾을 수 있게 돌려준다 */
    private Map<String, Long> saveAiCalls(Long companyId, Long handoverId, Long messageId, List<AiCall> aiCalls) {
        UUID responseId = UUID.randomUUID();    // AI 서버를 부른 한 번을 가리킨다
        Map<String, Long> aiCallIds = new HashMap<>();

        for (AiCall aiCall : aiCalls) {
            Long aiCallId = insertAiCall(companyId, handoverId, messageId, responseId, aiCall);
            aiCallIds.put(aiCall.callRef(), aiCallId);
        }

        return aiCallIds;
    }

    /* 모델 호출 한 번을 한 행으로 넣고, 만든 행의 ID 를 돌려준다 */
    private Long insertAiCall(Long companyId, Long handoverId, Long messageId, UUID responseId, AiCall aiCall) {

        return jdbcClient.sql("""
                        insert into ai_calls (company_id, handover_id, message_id, purpose, trace_id, response_id,
                            call_ref, sent_at, model, prompt_version, reasoning_setting, input_tokens, output_tokens,
                            cache_read_tokens, cache_write_tokens, first_token_ms, total_ms, result, stop_reason,
                            cost_usd)
                        values (:companyId, :handoverId, :messageId, :purpose, :traceId, :responseId,
                            :callRef, :sentAt, :model, :promptVersion, :reasoningSetting, :inputTokens, :outputTokens,
                            :cacheReadTokens, :cacheWriteTokens, :firstTokenMs, :totalMs, :result, :stopReason,
                            :costUsd)
                        returning id
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("messageId", messageId)
                .param("responseId", responseId)
                .param("purpose", aiCall.purpose())
                .param("traceId", aiCall.traceId())
                .param("callRef", aiCall.callRef())
                .param("sentAt", aiCall.sentAt())
                .param("model", aiCall.model())
                .param("promptVersion", aiCall.promptVersion())
                .param("reasoningSetting", aiCall.reasoningSetting())
                .param("inputTokens", aiCall.inputTokens())
                .param("outputTokens", aiCall.outputTokens())
                .param("cacheReadTokens", aiCall.cacheReadTokens())
                .param("cacheWriteTokens", aiCall.cacheWriteTokens())
                .param("firstTokenMs", aiCall.firstTokenMs())
                .param("totalMs", aiCall.totalMs())
                .param("result", aiCall.result())
                .param("stopReason", aiCall.stopReason())
                .param("costUsd", aiCall.costUsd())
                .query(Long.class)
                .single();
    }

    /* 도구 호출을 그 도구를 부른 AI 호출에 연결해 저장한다 */
    private void saveToolCalls(
            Long companyId,
            Long handoverId,
            Map<String, Long> aiCallIds,
            List<ToolCall> toolCalls
    ) {
        Map<String, Integer> callCounts = new HashMap<>();

        for (ToolCall toolCall : toolCalls) {
            Long aiCallId = aiCallIds.get(toolCall.callRef());
            // 어느 AI 호출에서 나왔는지 모르면 남길 수 없다
            if (aiCallId == null) continue;

            // 같은 AI 호출 안에서 0부터 매기는 순서
            int callIndex = callCounts.merge(toolCall.callRef(), 1, Integer::sum) - 1;
            insertToolCall(companyId, handoverId, aiCallId, callIndex, toolCall);
        }
    }

    /* target_id 는 비울 수 없는 컬럼이라 대상이 없으면 빈 문자열로 넣는다 */
    private void insertToolCall(Long companyId, Long handoverId, Long aiCallId, int callIndex, ToolCall toolCall) {
        Map<String, Object> arguments = toolCall.arguments() == null ? Map.of() : toolCall.arguments();

        jdbcClient.sql("""
                        insert into ai_tool_calls (company_id, handover_id, ai_call_id, call_index, conversation_id,
                            tool_name, target_id, arguments, result, called_at)
                        values (:companyId, :handoverId, :aiCallId, :callIndex, :conversationId,
                            :toolName, coalesce(:targetId, ''), cast(:arguments as jsonb), :result, :calledAt)
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("aiCallId", aiCallId)
                .param("callIndex", callIndex)
                .param("conversationId", toolCall.conversationId())
                .param("toolName", toolCall.toolName())
                .param("targetId", toolCall.targetId())
                .param("arguments", objectMapper.writeValueAsString(arguments))
                .param("result", toolCall.result())
                .param("calledAt", toolCall.calledAt())
                .update();
    }
}
