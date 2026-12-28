package com.nagalge.domain.handover.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

// 건 종료 작업(jobs의 close, JOB-09). 건 하나에 작업 하나다
@Repository
@RequiredArgsConstructor
public class CloseJobRepository {
    private final JdbcClient jdbc;

    // 종료한 건에서 기다리거나 돌던 작업을 멈춘다. 실행권을 비워 늦게 끝난 결과도 저장되지 않는다
    public void stopOthers(long companyId, long handoverId) {
        jdbc.sql("""
                        update jobs set status = 'stopped', finished_at = now(), lease_token = null, lease_expires_at = null
                        where company_id = :companyId and handover_id = :handoverId
                          and kind <> 'close' and finished_at is null
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .update();
    }

    // closeReason: before_approval(승인 전), declared(선언 뒤), deadline(1개월 기한). 재시도해도 바뀌지 않는다
    public void enqueue(long companyId, long handoverId, String closeReason) {
        jdbc.sql("""
                        insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload)
                        values (:companyId, :handoverId, 'close', 'waiting', gen_random_uuid(), :dedupeKey,
                                jsonb_build_object('closeReason', cast(:closeReason as text)))
                        on conflict (dedupe_key) do nothing
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("dedupeKey", "close/" + handoverId)
                .param("closeReason", closeReason)
                .update();
    }
}
