package com.nagalge.domain.material.repository;

import com.nagalge.domain.material.entity.HandoverMaterial;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 건에 올린 자료 (TBL-010)와 자료 처리 회차 */
public interface HandoverMaterialRepository extends JpaRepository<HandoverMaterial, Long> {
    // 접수된 자료는 작업자가 추출을 시작하기 전까지 pending 상태일 수 있다.
    String PENDING_MATERIALS = """
            from handover_materials m
            where m.company_id = :companyId and m.handover_id = :handoverId and m.status = 'pending'
              and not exists (
                  select 1 from jobs j
                  where j.company_id = m.company_id and j.handover_id = m.handover_id
                    and j.kind = 'material_process' and j.target_type = 'material' and j.target_id = m.id
                    and j.finished_at is null
              )
            """;

    // 그래프 추출까지 성공한 자료만 원본을 지운다. 그래프를 붙이기 전에 처리한 자료의 원본은 남는다
    String DELETABLE_ORIGINALS = """
            select m.* from handover_materials m
            where m.status = 'succeeded' and m.storage_path is not null
              and exists (
                  select 1 from jobs j
                  where j.handover_id = m.handover_id and j.kind = 'material_process' and j.target_id = m.id
                    and j.status = 'succeeded' and j.payload @> '{"graphExtracted": true}'
              )
            """;

    Optional<HandoverMaterial> findByIdAndHandoverId(Long id, Long handoverId);

    // 올린 순서대로
    List<HandoverMaterial> findByHandoverIdOrderById(Long handoverId);

    boolean existsByHandoverIdAndFileNameAndContentHash(Long handoverId, String fileName, String contentHash);

    // failureCode: 실패가 아니면 null
    @Modifying
    @Query("update HandoverMaterial m set m.status = :status, m.failureCode = :failureCode where m.id = :id")
    void updateStatus(@Param("id") long id, @Param("status") String status, @Param("failureCode") String failureCode);

    @Modifying
    @Query("update HandoverMaterial m set m.fileDatedAt = :fileDatedAt where m.id = :id")
    void updateFileDatedAt(@Param("id") long id, @Param("fileDatedAt") OffsetDateTime fileDatedAt);

    @Query(value = DELETABLE_ORIGINALS + " and m.id = :id", nativeQuery = true)
    Optional<HandoverMaterial> findDeletableOriginal(@Param("id") long id);

    @Query(value = DELETABLE_ORIGINALS + " order by m.id limit :limit", nativeQuery = true)
    List<HandoverMaterial> findDeletableOriginals(@Param("limit") int limit);

    // 이미 표시했으면 0
    @Modifying
    @Query(value = """
            update handover_materials set original_deleted_at = now(), storage_path = null
            where id = :id and storage_path is not null
            """, nativeQuery = true)
    int markOriginalDeleted(@Param("id") long id);

    // 건 합계는 handovers.material_total_bytes에 둔다
    @Query(value = "select material_total_bytes from handovers where id = :id", nativeQuery = true)
    long usedBytes(@Param("id") long id);

    // 1GB를 넘지 않을 때만 더한다. 0이면 자리가 없다
    @Modifying
    @Query(value = """
            update handovers set material_total_bytes = material_total_bytes + :bytes
            where id = :id and material_total_bytes + :bytes <= 1073741824
            """, nativeQuery = true)
    int reserve(@Param("id") long id, @Param("bytes") long bytes);

    // 지운 자료의 크기를 합계에서 뺀다. 합계가 어긋나 있어도 0 아래로는 내려가지 않는다
    @Modifying
    @Query(value = """
            update handovers set material_total_bytes = greatest(material_total_bytes - :bytes, 0) where id = :id
            """, nativeQuery = true)
    void release(@Param("id") long id, @Param("bytes") long bytes);

    @Query(value = "select count(*) " + PENDING_MATERIALS, nativeQuery = true)
    long countPending(@Param("companyId") long companyId, @Param("handoverId") long handoverId);

    @Modifying
    @Query(value = """
            insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key)
            select m.company_id, m.handover_id, 'material_process', 'waiting', 'material', m.id, :round,
                   concat(m.company_id, '/', m.handover_id, '/material_process/', m.id, '/', cast(:round as text))
            """ + PENDING_MATERIALS, nativeQuery = true)
    int enqueuePending(@Param("companyId") long companyId, @Param("handoverId") long handoverId,
                       @Param("round") UUID round);

    @Query(value = """
            select count(*) from jobs
            where company_id = :companyId and handover_id = :handoverId and kind = 'material_process'
              and round_key = (
                  select round_key from jobs
                  where company_id = :companyId and handover_id = :handoverId
                    and (kind = 'material_process' or (kind = 'graph_build' and target_type is null))
                  order by id desc limit 1
              )
            """, nativeQuery = true)
    long countLatestRoundMaterials(@Param("companyId") long companyId, @Param("handoverId") long handoverId);

    // 삭제 자료의 정리 작업을 이번 회차의 그래프 재구성에 연결한다.
    // 정리는 삭제 직후 돌아 먼저 끝날 수 있으므로, 끝났는지가 아니라 회차에 넣은 적이 있는지로 고른다.
    // 파일 처리와 삭제 정리가 모두 성공할 때까지 실행 시각을 열지 않는다.
    @Modifying
    @Query(value = """
            insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, payload, run_at)
            select :companyId, :handoverId, 'graph_build', 'waiting', :round,
                   concat(:companyId, '/', :handoverId, '/graph_build/', cast(:round as text)),
                   jsonb_build_object('cleanupJobIds', jsonb_agg(cast(cleanup.id as text) order by cleanup.id)),
                   cast('infinity' as timestamptz)
            from jobs cleanup
            where cleanup.company_id = :companyId and cleanup.handover_id = :handoverId
              and cleanup.kind = 'graph_build' and cleanup.target_type = 'material'
              and not exists (
                  select 1 from jobs rebuild
                  where rebuild.company_id = cleanup.company_id and rebuild.handover_id = cleanup.handover_id
                    and rebuild.kind = 'graph_build' and rebuild.target_type is null
                    and (rebuild.payload -> 'cleanupJobIds') @> jsonb_build_array(cast(cleanup.id as text))
              )
            having count(*) > 0
            """, nativeQuery = true)
    int enqueueGraphRebuild(@Param("companyId") long companyId, @Param("handoverId") long handoverId,
                            @Param("round") UUID round);

    // 실패한 파일을 지웠거나 다른 파일로 바꿨으면 건의 처리 상태(settle)처럼 그 실패를 기다리지 않는다.
    // 실패한 정리도 나중에 같은 자료의 정리가 성공했으면 기다리지 않는다.
    @Modifying
    @Query(value = """
            update jobs rebuild set run_at = now()
            where rebuild.kind = 'graph_build' and rebuild.target_type is null
              and rebuild.status = 'waiting' and rebuild.finished_at is null
              and rebuild.run_at = cast('infinity' as timestamptz)
              and rebuild.payload -> 'cleanupJobIds' is not null
              and not exists (
                  select 1 from jobs material
                  where material.company_id = rebuild.company_id and material.handover_id = rebuild.handover_id
                    and material.round_key = rebuild.round_key and material.kind = 'material_process'
                    and (material.finished_at is null
                         or (material.status <> 'succeeded' and exists (
                             select 1 from handover_materials file where file.id = material.target_id
                               and not exists (
                                   select 1 from handover_materials replacement
                                   where replacement.replaces_material_id = file.id
                               )
                         )))
              )
              and not exists (
                  select 1 from jsonb_array_elements_text(rebuild.payload -> 'cleanupJobIds') as dependency(id)
                  where not exists (
                      select 1 from jobs cleanup
                      join jobs done on done.company_id = cleanup.company_id and done.handover_id = cleanup.handover_id
                        and done.kind = 'graph_build' and done.target_type = 'material'
                        and done.target_id = cleanup.target_id
                        and done.status = 'succeeded' and done.finished_at is not null
                        and (done.id = cleanup.id
                             or (cleanup.status = 'failed' and done.finished_at > cleanup.finished_at))
                      where cleanup.company_id = rebuild.company_id and cleanup.handover_id = rebuild.handover_id
                        and cleanup.id = cast(dependency.id as bigint)
                        and cleanup.kind = 'graph_build' and cleanup.target_type = 'material'
                  )
              )
            """, nativeQuery = true)
    int releaseReadyGraphRebuilds();
}
