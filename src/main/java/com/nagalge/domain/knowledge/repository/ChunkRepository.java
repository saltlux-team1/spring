package com.nagalge.domain.knowledge.repository;

import com.nagalge.domain.knowledge.service.TextChunker.Chunk;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

// 텍스트 조각(chunks)과 AI 호출 기록(ai_calls)
@Repository
@RequiredArgsConstructor
public class ChunkRepository {
    private final JdbcClient jdbc;

    public record SavedChunk(long id, String content) {}

    public record GraphChunk(long id, String content, String location) {}

    public record AiCall(String callRef, String purpose, String model, String promptVersion, String reasoningSetting,
                         OffsetDateTime sentAt, int inputTokens, int outputTokens, int cacheReadTokens,
                         int cacheWriteTokens, BigDecimal costUsd, Integer firstTokenMs, Integer totalMs,
                         String result, String stopReason, String traceId) {}

    // 자료마다 조각을 한 벌만 둔다. 다시 처리해도 조각 번호(id)는 그대로고, 글이 같으면 벡터도 다시 쓰지 않는다
    public void replace(long companyId, long handoverId, long materialId, List<Chunk> chunks) {
        for (Chunk c : chunks) {
            jdbc.sql("""
                            insert into chunks (company_id, handover_id, material_id, chunk_no, content, location,
                                                doc_id, start_char, end_char)
                            values (:companyId, :handoverId, :materialId, :no, :content, :location,
                                    :docId, :start, :end)
                            on conflict (material_id, chunk_no) do update
                            set content = excluded.content, location = excluded.location, doc_id = excluded.doc_id,
                                start_char = excluded.start_char, end_char = excluded.end_char,
                                embedding = case when chunks.content = excluded.content then chunks.embedding end
                            """)
                    .param("companyId", companyId)
                    .param("handoverId", handoverId)
                    .param("materialId", materialId)
                    .param("no", c.no())
                    .param("content", c.content())
                    .param("location", c.location())
                    .param("docId", Long.toString(materialId))
                    .param("start", c.start())
                    .param("end", c.end())
                    .update();
        }
        jdbc.sql("delete from chunks where material_id = :materialId and chunk_no > :last")
                .param("materialId", materialId)
                .param("last", chunks.size())
                .update();
    }

    public List<SavedChunk> findWithoutEmbedding(long materialId, int limit) {
        return jdbc.sql("""
                        select id, content from chunks
                        where material_id = :materialId and embedding is null order by chunk_no limit :limit
                        """)
                .param("materialId", materialId)
                .param("limit", limit)
                .query(SavedChunk.class)
                .list();
    }

    public List<GraphChunk> findForGraph(long companyId, long handoverId, long materialId) {
        return jdbc.sql("""
                        select id, content, location from chunks
                        where company_id = :companyId and handover_id = :handoverId and material_id = :materialId
                        order by chunk_no
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .query(GraphChunk.class)
                .list();
    }

    public void saveEmbedding(long materialId, long chunkId, String vector) {
        jdbc.sql("""
                        update chunks set embedding = cast(:vector as halfvec)
                        where id = :chunkId and material_id = :materialId
                        """)
                .param("vector", vector)
                .param("chunkId", chunkId)
                .param("materialId", materialId)
                .update();
    }

    public void deleteAll(long materialId) {
        jdbc.sql("delete from chunks where material_id = :materialId").param("materialId", materialId).update();
    }

    // responseId: HTTP 요청 한 번마다 새 값
    public void saveAiCalls(long companyId, long handoverId, UUID responseId, List<AiCall> calls) {
        for (AiCall c : calls) {
            jdbc.sql("""
                            insert into ai_calls (company_id, handover_id, purpose, trace_id, response_id, call_ref,
                                                  sent_at, model, prompt_version, reasoning_setting, input_tokens,
                                                  output_tokens, cache_read_tokens, cache_write_tokens,
                                                  first_token_ms, total_ms, result, stop_reason, cost_usd)
                            values (:companyId, :handoverId, :purpose, :traceId, :responseId, :callRef,
                                    :sentAt, :model, :promptVersion, :reasoningSetting, :inputTokens,
                                    :outputTokens, :cacheReadTokens, :cacheWriteTokens,
                                    :firstTokenMs, :totalMs, :result, :stopReason, :costUsd)
                            """)
                    .param("companyId", companyId)
                    .param("handoverId", handoverId)
                    .param("responseId", responseId)
                    .param("purpose", c.purpose())
                    .param("traceId", c.traceId())
                    .param("callRef", c.callRef())
                    .param("sentAt", c.sentAt())
                    .param("model", c.model())
                    .param("promptVersion", c.promptVersion())
                    .param("reasoningSetting", c.reasoningSetting())
                    .param("inputTokens", c.inputTokens())
                    .param("outputTokens", c.outputTokens())
                    .param("cacheReadTokens", c.cacheReadTokens())
                    .param("cacheWriteTokens", c.cacheWriteTokens())
                    .param("firstTokenMs", c.firstTokenMs())
                    .param("totalMs", c.totalMs())
                    .param("result", c.result())
                    .param("stopReason", c.stopReason())
                    .param("costUsd", c.costUsd())
                    .update();
        }
    }
}
