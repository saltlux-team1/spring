package com.nagalge.domain.evaluation.repository;

import com.nagalge.domain.evaluation.dto.EvalAiDto.AiCall;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 평가에서 부른 외부 모델 호출 기록 (TBL-030). 쌓기만 한다 */
@Repository
@RequiredArgsConstructor
public class EvalAiCallRepository {
    // 모델에 없는 설정은 not null 칸에 이 값으로 적는다
    private static final String NONE = "none";

    private final JdbcClient jdbcClient;

    /** 한 문항의 저장 한 번을 response_id 하나로 묶고, 호출 참조(call_ref)로 구분한다 */
    public void saveAll(long companyId, long handoverId, List<AiCall> calls) {
        UUID responseId = UUID.randomUUID();
        for (AiCall call : calls) {
            save(companyId, handoverId, responseId, call);
        }
    }

    private void save(long companyId, long handoverId, UUID responseId, AiCall call) {
        jdbcClient.sql("""
                        insert into ai_calls (company_id, handover_id, purpose, trace_id, response_id, call_ref,
                            sent_at, model, prompt_version, reasoning_setting, input_tokens, output_tokens,
                            cache_read_tokens, cache_write_tokens, first_token_ms, total_ms, result, stop_reason, cost_usd)
                        values (:companyId, :handoverId, :purpose, :traceId, :responseId, :callRef, :sentAt,
                            :model, :promptVersion, :reasoningSetting, :inputTokens, :outputTokens, :cacheReadTokens,
                            :cacheWriteTokens, :firstTokenMs, :totalMs, :result, :stopReason, :costUsd)
                        on conflict (company_id, handover_id, response_id, call_ref) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("purpose", call.purpose())
                .param("traceId", call.traceId())
                .param("responseId", responseId)
                .param("callRef", call.callRef())
                .param("sentAt", call.sentAt())
                .param("model", call.model())
                .param("promptVersion", call.promptVersion() == null ? NONE : call.promptVersion())
                .param("reasoningSetting", call.reasoningSetting() == null ? NONE : call.reasoningSetting())
                .param("inputTokens", call.inputTokens())
                .param("outputTokens", call.outputTokens())
                .param("cacheReadTokens", call.cacheReadTokens())
                .param("cacheWriteTokens", call.cacheWriteTokens())
                .param("firstTokenMs", call.firstTokenMs())
                .param("totalMs", call.totalMs())
                .param("result", call.result())
                .param("stopReason", call.stopReason())
                .param("costUsd", call.costUsd() == null ? BigDecimal.ZERO : call.costUsd())
                .update();
    }
}
