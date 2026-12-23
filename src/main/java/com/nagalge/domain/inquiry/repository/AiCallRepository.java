package com.nagalge.domain.inquiry.repository;

import com.nagalge.domain.inquiry.dto.BetaAnswerDto.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/* AI 호출 기록 (TBL-030)과 도구 호출 기록 (TBL-031). 쌓기만 한다 */
@Repository
public class AiCallRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public AiCallRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void save(Long companyId, Long handoverId, Long messageId, Response response) {
        UUID responseId = UUID.randomUUID();    // AI 서버를 부른 한 번을 가리킨다
        Map<String, Long> ids = new HashMap<>();
        for (AiCall call : response.aiCalls()) {
            ids.put(call.callRef(), jdbc.sql("""
                            insert into ai_calls (company_id, handover_id, message_id, purpose, trace_id, response_id,
                                call_ref, sent_at, model, prompt_version, reasoning_setting, input_tokens, output_tokens,
                                cache_read_tokens, cache_write_tokens, first_token_ms, total_ms, result, stop_reason, cost_usd)
                            values (:companyId, :handoverId, :messageId, :purpose, :traceId, :responseId,
                                :callRef, :sentAt, :model, :promptVersion, :reasoningSetting, :inputTokens, :outputTokens,
                                :cacheReadTokens, :cacheWriteTokens, :firstTokenMs, :totalMs, :result, :stopReason, :costUsd)
                            returning id
                            """)
                    .param("companyId", companyId)
                    .param("handoverId", handoverId)
                    .param("messageId", messageId)
                    .param("responseId", responseId)
                    .param("purpose", call.purpose())
                    .param("traceId", call.traceId())
                    .param("callRef", call.callRef())
                    .param("sentAt", call.sentAt())
                    .param("model", call.model())
                    .param("promptVersion", call.promptVersion())
                    .param("reasoningSetting", call.reasoningSetting())
                    .param("inputTokens", call.inputTokens())
                    .param("outputTokens", call.outputTokens())
                    .param("cacheReadTokens", call.cacheReadTokens())
                    .param("cacheWriteTokens", call.cacheWriteTokens())
                    .param("firstTokenMs", call.firstTokenMs())
                    .param("totalMs", call.totalMs())
                    .param("result", call.result())
                    .param("stopReason", call.stopReason())
                    .param("costUsd", call.costUsd())
                    .query(Long.class).single());
        }

        Map<String, Integer> counts = new HashMap<>();
        for (ToolCall call : response.toolCalls()) {
            Long aiCallId = ids.get(call.callRef());
            if (aiCallId == null) {
                continue;   // 어느 AI 호출에서 나왔는지 모르면 남길 수 없다
            }
            jdbc.sql("""
                            insert into ai_tool_calls (company_id, handover_id, ai_call_id, call_index, conversation_id,
                                tool_name, target_id, arguments, result, called_at)
                            values (:companyId, :handoverId, :aiCallId, :callIndex, :conversationId,
                                :toolName, coalesce(:targetId, ''), cast(:arguments as jsonb), :result, :calledAt)
                            """)
                    .param("companyId", companyId)
                    .param("handoverId", handoverId)
                    .param("aiCallId", aiCallId)
                    .param("callIndex", counts.merge(call.callRef(), 1, Integer::sum) - 1)
                    .param("conversationId", call.conversationId())
                    .param("toolName", call.toolName())
                    .param("targetId", call.targetId())
                    .param("arguments", json.writeValueAsString(call.arguments() == null ? Map.of() : call.arguments()))
                    .param("result", call.result())
                    .param("calledAt", call.calledAt())
                    .update();
        }
    }
}
