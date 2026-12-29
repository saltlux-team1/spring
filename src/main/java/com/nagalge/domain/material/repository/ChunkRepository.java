package com.nagalge.domain.material.repository;

import com.nagalge.domain.knowledge.entity.Chunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/** 자료에서 나눈 텍스트 조각 (TBL-011) */
public interface ChunkRepository extends JpaRepository<Chunk, Long> {
    record GraphChunk(long id, String content, String location) {}

    // 다시 처리해도 조각 번호(id)는 그대로고, 글이 같으면 벡터도 다시 만들지 않는다
    @Modifying
    @Query(value = """
            insert into chunks (company_id, handover_id, material_id, chunk_no, content, location,
                                doc_id, start_char, end_char)
            values (:companyId, :handoverId, :materialId, :chunkNo, :content, :location,
                    cast(:materialId as text), :startChar, :endChar)
            on conflict (material_id, chunk_no) do update
            set content = excluded.content, location = excluded.location, doc_id = excluded.doc_id,
                start_char = excluded.start_char, end_char = excluded.end_char,
                embedding = case when chunks.content = excluded.content then chunks.embedding end
            """, nativeQuery = true)
    void upsert(
            @Param("companyId") long companyId,
            @Param("handoverId") long handoverId,
            @Param("materialId") long materialId,
            @Param("chunkNo") int chunkNo,
            @Param("content") String content,
            @Param("location") String location,
            @Param("startChar") int startChar,
            @Param("endChar") int endChar
    );

    // 다시 나눈 조각이 전보다 적으면 남는 뒤쪽 조각을 지운다
    @Modifying
    @Query("delete from Chunk c where c.materialId = :materialId and c.chunkNo > :lastChunkNo")
    void deleteAfter(@Param("materialId") long materialId, @Param("lastChunkNo") int lastChunkNo);

    @Modifying
    @Query("delete from Chunk c where c.materialId = :materialId")
    void deleteByMaterialId(@Param("materialId") long materialId);

    // embedding은 엔티티에 없어 native query로 찾는다
    @Query(value = """
            select * from chunks
            where material_id = :materialId and embedding is null
            order by chunk_no limit :limit
            """, nativeQuery = true)
    List<Chunk> findWithoutEmbedding(@Param("materialId") long materialId, @Param("limit") int limit);

    @Query("""
            select c.id, c.content, c.location from Chunk c
            where c.companyId = :companyId and c.handoverId = :handoverId and c.materialId = :materialId
            order by c.chunkNo
            """)
    List<GraphChunk> findForGraph(
            @Param("companyId") long companyId,
            @Param("handoverId") long handoverId,
            @Param("materialId") long materialId
    );

    @Modifying
    @Query(value = """
            update chunks set embedding = cast(:vector as halfvec)
            where id = :chunkId and material_id = :materialId
            """, nativeQuery = true)
    void updateEmbedding(
            @Param("materialId") long materialId,
            @Param("chunkId") long chunkId,
            @Param("vector") String vector
    );
}
