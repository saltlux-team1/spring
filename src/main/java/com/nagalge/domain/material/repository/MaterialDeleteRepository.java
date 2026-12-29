package com.nagalge.domain.material.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** API-023 자료를 지우기 전에 작업본(TBL-014)에서 그 자료로 채운 내용을 비운다 */
@Repository
@RequiredArgsConstructor
public class MaterialDeleteRepository {
    // 근거가 지울 자료뿐인 작업본 항목. 다른 자료의 조각도 근거면 고르지 않는다
    private static final String ONLY_FROM_MATERIAL = """
            w.handover_id = :handoverId
            and exists (
                select 1 from work_item_sources s join chunks c on c.id = s.chunk_id
                where s.work_item_id = w.id and c.material_id = :materialId
            )
            and not exists (
                select 1 from work_item_sources s join chunks c on c.id = s.chunk_id
                where s.work_item_id = w.id and c.material_id <> :materialId
            )
            """;

    private final JdbcClient jdbcClient;

    // 알파봇이 채운 항목만 비우고, 비운 항목 수를 돌려준다 (IS-58)
    public int clearWorkItems(long handoverId, long materialId) {
        return jdbcClient.sql("""
                        update work_items w
                        set content = '', source_type = null, material_value = null,
                            lock_version = lock_version + 1, updated_by = null, updated_at = now()
                        where w.source_type = 'material' and
                        """ + ONLY_FROM_MATERIAL)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .update();
    }

    // 사람이 고친 글은 두고, 비교용으로 남긴 자료 쪽 값만 지운다.
    // 글은 그대로라 lock_version을 올리지 않는다. 올리면 쓰고 있던 사람의 저장이 거절된다
    public void clearMaterialValues(long handoverId, long materialId) {
        jdbcClient.sql("""
                        update work_items w set material_value = null
                        where w.source_type = 'member' and w.material_value is not null and
                        """ + ONLY_FROM_MATERIAL)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .update();
    }
}
