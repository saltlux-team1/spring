package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

// SRC-004 원본 파일 삭제: 모든 단계가 성공한 자료의 원본만 지우고 감사 기록을 남긴다
@Slf4j
@Component
@RequiredArgsConstructor
public class OriginalCleaner {
    // 그래프 추출까지 성공한 자료만 고른다. 그래프를 붙이기 전에 처리한 자료의 원본은 남는다
    private static final String TARGETS = """
            select m.id, m.company_id, m.handover_id, m.storage_path from handover_materials m
            where m.status = 'succeeded' and m.storage_path is not null
              and exists (
                  select 1 from jobs j
                  where j.handover_id = m.handover_id and j.kind = 'material_process' and j.target_id = m.id
                    and j.status = 'succeeded' and j.payload @> '{"graphExtracted": true}'
              )
            """;

    private final JdbcClient jdbc;
    private final HandoverRepository cases;
    private final MaterialStorage storage;
    private final AuditService audit;
    private final TransactionTemplate transactions;

    // 지운 원본은 되살릴 수 없어 그래프 추출을 붙이고 확인할 때까지 꺼 둔다
    @Value("${nagalge.material.delete-originals:false}")
    private boolean enabled;

    private record Original(long id, long companyId, long handoverId, String storagePath) {}

    void clean(long materialId) {
        if (enabled) jdbc.sql(TARGETS + " and m.id = :id").param("id", materialId)
                .query(Original.class).optional().ifPresent(this::delete);
    }

    // 지우지 못했거나 감사 기록을 남기지 못한 원본을 다시 지운다
    void cleanLeft() {
        if (!enabled) return;
        List<Original> left = jdbc.sql(TARGETS + " order by m.id limit 100").query(Original.class).list();
        left.forEach(this::delete);
    }

    private void delete(Original o) {
        try {
            if (!storage.remove(o.storagePath())) {
                log.warn("원본을 지우지 못해 다시 시도할게요: materialId={}", o.id());
                return;
            }
            // 삭제 표시와 감사 기록은 함께 저장한다. 하나라도 실패하면 둘 다 남지 않아 다음에 다시 한다
            transactions.executeWithoutResult(tx -> {
                cases.lockHandover(o.handoverId());
                int marked = jdbc.sql("""
                                update handover_materials set original_deleted_at = now(), storage_path = null
                                where id = :id and storage_path is not null
                                """)
                        .param("id", o.id()).update();
                if (marked == 1) audit.record(null, Long.toString(o.companyId()), "deleted",
                        Long.toString(o.handoverId()), "material", Long.toString(o.id()), requestKey(o.id()));
            });
        } catch (RuntimeException e) {
            log.warn("원본 삭제를 기록하지 못해 다시 시도할게요: materialId={}, {}", o.id(), e.getClass().getSimpleName());
        }
    }

    // 자료마다 하나로 정해진 키라 여러 번 시도해도 감사 기록은 1건이다
    private static UUID requestKey(long materialId) {
        return UUID.nameUUIDFromBytes(("original_delete/" + materialId).getBytes(StandardCharsets.UTF_8));
    }
}
