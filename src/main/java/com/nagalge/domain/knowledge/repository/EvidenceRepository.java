package com.nagalge.domain.knowledge.repository;

import com.nagalge.domain.knowledge.entity.Chunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface EvidenceRepository extends JpaRepository<Chunk, Long> {

    @Query(value = """
            SELECT c.id AS id,
                   c.content AS content,
                   c.location AS location,
                   c.doc_id AS docId,
                   c.start_char AS startChar,
                   c.end_char AS endChar,
                   m.file_name AS fileName,
                   (m.file_dated_at AT TIME ZONE 'Asia/Seoul')::date AS fileDate,
                   1 - (c.embedding <=> CAST(:queryVector AS halfvec(3072))) AS score
              FROM chunks c
              JOIN handover_materials m
                ON m.handover_id = c.handover_id
               AND m.id = c.material_id
             WHERE c.company_id  = :companyId
               AND c.handover_id = :handoverId
               AND c.embedding IS NOT NULL
             ORDER BY c.embedding <=> CAST(:queryVector AS halfvec(3072))
             LIMIT :limit
            """, nativeQuery = true)
    List<EvidenceHit> searchByVector(@Param("companyId") Long companyId,
                                     @Param("handoverId") Long handoverId,
                                     @Param("queryVector") String queryVector,
                                     @Param("limit") int limit);

    // 인터페이스 기반 projection
    interface EvidenceHit {
        Long getId();
        String getContent();
        String getLocation();
        String getDocId();
        Integer getStartChar();
        Integer getEndChar();
        String getFileName();
        java.time.LocalDate getFileDate();
        Double getScore();
    }
}
