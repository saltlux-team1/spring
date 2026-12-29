package com.nagalge.domain.document.repository;

import com.nagalge.domain.document.entity.WorkItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 작업본 항목 (work_items)과 그 출처 (work_item_sources) */
@Repository
public interface WorkItemRepository extends JpaRepository<WorkItem, Long> {
    // 건의 작업본 항목 전부
    List<WorkItem> findByHandoverId(Long handoverId);

    // 이 건의 작업본 항목 하나 (다른 건의 항목 번호면 비어 있음)
    Optional<WorkItem> findByIdAndHandoverId(Long id, Long handoverId);

    // 출처 한 줄: 어느 항목의 근거인지 + 파일 이름, 위치, 날짜 (원문 내용은 읽지 않음)
    interface SourceRow {
        Long getWorkItemId();
        String getFileName();
        String getLocation();
        Instant getFileDatedAt();   // timestamptz는 native 쿼리에서 Instant로 옴
    }

    // work_item_sources -> chunks(위치) -> handover_materials(파일 이름, 날짜)
    // 같은 조각이 내용과 자료 쪽 값 둘 다의 근거일 수 있어 distinct로 한 번만
    @Query(value = """
            select distinct s.work_item_id as "workItemId",
                   m.file_name             as "fileName",
                   c.location              as "location",
                   m.file_dated_at         as "fileDatedAt"
            from work_item_sources s
            join chunks c on c.handover_id = s.handover_id and c.id = s.chunk_id
            join handover_materials m on m.handover_id = c.handover_id and m.id = c.material_id
            where s.handover_id = :handoverId
            order by s.work_item_id, m.file_name, c.location
            """, nativeQuery = true)
    List<SourceRow> findSources(long handoverId);

    // 승인 요청본에 복사할 출처 한 줄. 베타봇이 본문을 찾을 수 있게 조각 번호와 무엇의 근거인지도 읽는다
    interface CitedSourceRow {
        Long getWorkItemId();
        Long getChunkId();
        String getTarget();
        String getFileName();
        String getLocation();
        Instant getFileDatedAt();
    }

    @Query(value = """
            select s.work_item_id  as "workItemId",
                   s.chunk_id      as "chunkId",
                   s.target        as "target",
                   m.file_name     as "fileName",
                   c.location      as "location",
                   m.file_dated_at as "fileDatedAt"
            from work_item_sources s
            join chunks c on c.handover_id = s.handover_id and c.id = s.chunk_id
            join handover_materials m on m.handover_id = c.handover_id and m.id = c.material_id
            where s.handover_id = :handoverId
            order by s.work_item_id, m.file_name, c.location, s.chunk_id
            """, nativeQuery = true)
    List<CitedSourceRow> findCitedSources(long handoverId);

    @Query(value = """
            select distinct cast(chunk_id as text) from work_item_sources
            where company_id = :companyId and handover_id = :handoverId and work_item_id = :workItemId
            """, nativeQuery = true)
    List<String> findSourceChunkIds(long companyId, long handoverId, long workItemId);

    // 글을 비운 항목의 출처를 모두 지움 (자료 파일과 조각은 그대로)
    @Modifying
    @Query(value = """
            delete from work_item_sources
            where handover_id = :handoverId and work_item_id = :workItemId
            """, nativeQuery = true)
    void deleteSources(long handoverId, long workItemId);
}
