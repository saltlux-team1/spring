package com.nagalge.domain.knowledge.repository;

import com.nagalge.domain.knowledge.entity.HandoverMaterial;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface HandoverMaterialRepository extends JpaRepository<HandoverMaterial, Long> {
    @Query("select coalesce(sum(m.sizeBytes), 0) from HandoverMaterial m where m.handoverId = :handoverId")
    long sumSizeBytes(@Param("handoverId") Long handoverId);
}
