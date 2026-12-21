package com.nagalge.domain.knowledge.repository;

import com.nagalge.domain.knowledge.entity.HandoverMaterial;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface HandoverMaterialRepository extends JpaRepository<HandoverMaterial, Long> {
    @Query("select coalesce(sum(m.sizeBytes), 0) from HandoverMaterial m where m.handoverId = :handoverId")
    long sumSizeBytes(@Param("handoverId") Long handoverId);

    HandoverMaterial findByIdAndHandoverId(Long id, Long handoverId);

    // 올린 순서대로
    List<HandoverMaterial> findByHandoverIdOrderById(Long handoverId);

    boolean existsByHandoverIdAndFileNameAndContentHash(Long handoverId, String fileName, String contentHash);

    // 같은 건의 요청을 줄 세운다 (용량 계산이 겹치지 않게)
    @Query(value = "select id from handovers where id = :id for update", nativeQuery = true)
    Long lockHandover(@Param("id") long id);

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
}
