package com.nagalge.domain.latestitem.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** 최신본 확정이 접수하는 그래프 반영 작업 (JOB-05, jobs의 graph_update). 실행은 지식그래프 기능이 한다 */
@Repository
@RequiredArgsConstructor
public class LatestConfirmJobRepository {
    private final JdbcClient jdbcClient;

    // 이 건을 확정한 적이 있는지. 작업본 수정(API-030)이 등록한 작업에는 target_type이 있다
    public boolean existsConfirmed(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select exists (
                            select 1 from jobs
                            where company_id = :companyId and handover_id = :handoverId
                              and kind = 'graph_update' and target_type is null
                        )
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(Boolean.class)
                .single();
    }

    // 다시 확정한 값의 반영. 첫 확정과 달리 초안(JOB-06)으로 이어지면 안 되므로 중복 방지 키를 따로 쓴다.
    // TODO: JOB-05가 이 작업을 가져가 반영한 뒤 JOB-07을 등록해야 한다. 그 전에는 대기로 남는다
    public void enqueueReconfirm(long companyId, long handoverId, UUID roundKey, JsonNode payload) {
        jdbcClient.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'graph_update', 'waiting', :roundKey, :dedupeKey,
                                cast(:payload as jsonb))
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("roundKey", roundKey)
                .param("dedupeKey", "graph-update:reconfirm:" + companyId + ":" + handoverId + ":" + roundKey)
                .param("payload", payload.toString())
                .update();
    }

    public long findId(long companyId, long handoverId, UUID roundKey) {
        return jdbcClient.sql("""
                        select id from jobs
                        where company_id = :companyId and handover_id = :handoverId
                          and kind = 'graph_update' and round_key = :roundKey
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("roundKey", roundKey)
                .query(Long.class)
                .single();
    }
}
