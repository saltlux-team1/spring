package com.nagalge.domain.evidence.repository;

import com.nagalge.domain.evidence.entity.Chunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** 근거 찾기 (IAPI-012)가 읽는 조각과 승인본. 모든 조회에 회사·건 조건을 붙인다 */
public interface EvidenceRepository extends JpaRepository<Chunk, Long> {

    @Query(value = """
            SELECT graph_revision FROM handover_documents
             WHERE company_id = :companyId AND handover_id = :handoverId AND id = :documentId
            """, nativeQuery = true)
    UUID findDocumentGraphRevision(@Param("companyId") Long companyId, @Param("handoverId") Long handoverId,
                                   @Param("documentId") Long documentId);

    @Query(value = """
            SELECT id FROM handover_questions
             WHERE company_id = :companyId AND handover_id = :handoverId AND id IN (:ids)
            """, nativeQuery = true)
    List<Long> findQuestionIds(@Param("companyId") Long companyId, @Param("handoverId") Long handoverId,
                               @Param("ids") Collection<Long> ids);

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
    /** 뜻이 가까운 순으로 찾는다 (코사인 거리). 지금은 BM25 를 쓰고 있어 테스트에서만 부른다 */
    List<EvidenceHit> searchByVector(
            @Param("companyId") Long companyId,
            @Param("handoverId") Long handoverId,
            @Param("queryVector") String queryVector,
            @Param("limit") int limit
    );

    /** BM25 로 찾은 조각의 본문과 출처. 번호로 찾아도 회사·건 조건을 다시 붙인다 */
    @Query(value = """
            SELECT c.id AS id,
                   c.content AS content,
                   c.location AS location,
                   c.doc_id AS docId,
                   c.start_char AS startChar,
                   c.end_char AS endChar,
                   m.file_name AS fileName,
                   (m.file_dated_at AT TIME ZONE 'Asia/Seoul')::date AS fileDate
              FROM chunks c
              JOIN handover_materials m
                ON m.handover_id = c.handover_id
               AND m.id = c.material_id
             WHERE c.company_id  = :companyId
               AND c.handover_id = :handoverId
               AND c.id IN (:ids)
            """, nativeQuery = true)
    List<ChunkRow> findChunks(
            @Param("companyId") Long companyId,
            @Param("handoverId") Long handoverId,
            @Param("ids") Collection<Long> ids
    );

    /** 색인할 조각 본문 */
    @Query("""
            select chunk.id as id, chunk.content as content from Chunk chunk
             where chunk.companyId = :companyId and chunk.handoverId = :handoverId
            """)
    List<ChunkText> findTexts(@Param("companyId") Long companyId, @Param("handoverId") Long handoverId);

    /** 조각이 추가되거나 지워지면 값이 바뀐다 (조각 수, 마지막 번호) */
    @Query("""
            select concat(count(chunk), '-', coalesce(max(chunk.id), 0)) from Chunk chunk
             where chunk.companyId = :companyId and chunk.handoverId = :handoverId
            """)
    String findVersion(@Param("companyId") Long companyId, @Param("handoverId") Long handoverId);

    // ---- 조회 결과를 받는 인터페이스 ----

    /** 색인할 때 쓰는 조각 */
    interface ChunkText {
        Long getId();
        String getContent();
    }

    /** 조각과 그 조각이 나온 자료 */
    interface ChunkRow {
        Long getId();
        String getContent();
        String getLocation();
        String getDocId();
        Integer getStartChar();
        Integer getEndChar();
        String getFileName();
        LocalDate getFileDate();
    }

    /** 벡터 검색 결과. 점수는 코사인 유사도다 */
    interface EvidenceHit extends ChunkRow {
        Double getScore();
    }
}
