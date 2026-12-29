package com.nagalge.domain.latestitem.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** 최신본 확정 목록 (TBL-012 latest_items, TBL-013 latest_candidates) */
@Repository
@RequiredArgsConstructor
public class LatestItemRepository {
    public static final String WAITING = "waiting";         // 확정 대기
    public static final String CONFIRMED = "confirmed";     // 확정
    public static final String RECONFIRM = "reconfirm";     // 다시 확정 필요

    private final JdbcClient jdbcClient;

    public record LatestItem(
            long id,
            String label,
            String subject,
            String status
    ) {}

    public record Candidate(
            long chunkId,
            String value,
            LocalDate decidedOn,    // 날짜를 확인할 수 없으면 null
            boolean proposed,       // 서버가 최신으로 추천한 값
            boolean confirmed       // 사람이 확정한 값
    ) {}

    // 화면에 보여 줄 후보와 출처. 원문 내용은 읽지 않는다
    public record CandidateDetail(
            long id,
            long itemId,
            long chunkId,
            String value,
            LocalDate decidedOn,        // 날짜를 확인할 수 없으면 null
            String fileName,
            String location,
            OffsetDateTime fileDatedAt, // 파일 날짜를 모르면 null
            boolean proposed,
            boolean confirmed
    ) {}

    public List<LatestItem> findItems(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select id, label, subject, status from latest_items
                        where company_id = :companyId and handover_id = :handoverId
                        order by id
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(LatestItem.class)
                .list();
    }

    public List<Candidate> findCandidates(long itemId) {
        return jdbcClient.sql("""
                        select chunk_id, value_text as value, decided_on, is_proposed as proposed,
                               is_confirmed as confirmed
                        from latest_candidates where latest_item_id = :itemId
                        order by id
                        """)
                .param("itemId", itemId)
                .query(Candidate.class)
                .list();
    }

    // 건의 후보를 한 번에 읽는다. 항목마다 따로 읽으면 항목 수만큼 조회가 늘어난다
    public List<CandidateDetail> findCandidateDetails(long companyId, long handoverId) {
        return jdbcClient.sql("""
                        select c.id, c.latest_item_id as item_id, c.chunk_id, c.value_text as value, c.decided_on,
                               m.file_name, k.location, m.file_dated_at,
                               c.is_proposed as proposed, c.is_confirmed as confirmed
                        from latest_candidates c
                        join chunks k on k.handover_id = c.handover_id and k.id = c.chunk_id
                        join handover_materials m on m.handover_id = k.handover_id and m.id = k.material_id
                        where c.company_id = :companyId and c.handover_id = :handoverId
                        order by c.id
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .query(CandidateDetail.class)
                .list();
    }

    public long insertItem(long companyId, long handoverId, String label, String subject) {
        return jdbcClient.sql("""
                        insert into latest_items (company_id, handover_id, label, subject, status)
                        values (:companyId, :handoverId, :label, :subject, :status)
                        returning id
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("label", label)
                .param("subject", subject)
                .param("status", WAITING)
                .query(Long.class)
                .single();
    }

    public void insertCandidate(long companyId, long handoverId, long itemId, Candidate candidate) {
        jdbcClient.sql("""
                        insert into latest_candidates (company_id, handover_id, latest_item_id, chunk_id, value_text,
                            decided_on, is_proposed)
                        values (:companyId, :handoverId, :itemId, :chunkId, :value, :decidedOn, :proposed)
                        """)
                .param("companyId", companyId)
                .param("handoverId", handoverId)
                .param("itemId", itemId)
                .param("chunkId", candidate.chunkId())
                .param("value", candidate.value())
                .param("decidedOn", candidate.decidedOn())
                .param("proposed", candidate.proposed())
                .update();
    }

    public void requireReconfirm(long itemId) {
        jdbcClient.sql("""
                        update latest_items set status = :status, confirmed_at = null, confirmed_by = null
                        where id = :itemId
                        """)
                .param("status", RECONFIRM)
                .param("itemId", itemId)
                .update();
    }

    // 확정한 값이 지울 자료에서 나왔으면 다시 확정하게 한다. 자료를 지우기 전에 불러야 확정한 후보를 찾을 수 있다
    public void requireReconfirmByMaterial(long handoverId, long materialId) {
        jdbcClient.sql("""
                        update latest_items i set status = :status, confirmed_at = null, confirmed_by = null
                        where i.handover_id = :handoverId and exists (
                            select 1 from latest_candidates c join chunks k on k.id = c.chunk_id
                            where c.latest_item_id = i.id and c.is_confirmed and k.material_id = :materialId
                        )
                        """)
                .param("status", RECONFIRM)
                .param("handoverId", handoverId)
                .param("materialId", materialId)
                .update();
    }

    // 확정을 기다리는 항목이 하나라도 있는지
    public boolean existsUnconfirmed(long handoverId) {
        return jdbcClient.sql("""
                        select exists (
                            select 1 from latest_items where handover_id = :handoverId and status <> :confirmed
                        )
                        """)
                .param("handoverId", handoverId)
                .param("confirmed", CONFIRMED)
                .query(Boolean.class)
                .single();
    }

    // 작업본이 있는지. 작업본 항목은 AI 초안(JOB-06)을 저장할 때 처음 생긴다
    public boolean existsWorkItem(long handoverId) {
        return jdbcClient.sql("select exists (select 1 from work_items where handover_id = :handoverId)")
                .param("handoverId", handoverId)
                .query(Boolean.class)
                .single();
    }

    // 고른 후보 하나만 확정으로 남긴다. 확정은 항목마다 하나뿐이라(유니크 인덱스) 앞의 확정을 먼저 푼다
    public void confirm(long itemId, long candidateId, long memberId, OffsetDateTime now) {
        jdbcClient.sql("""
                        update latest_candidates set is_confirmed = false
                        where latest_item_id = :itemId and is_confirmed
                        """)
                .param("itemId", itemId)
                .update();
        jdbcClient.sql("""
                        update latest_candidates set is_confirmed = true
                        where id = :candidateId and latest_item_id = :itemId
                        """)
                .param("candidateId", candidateId)
                .param("itemId", itemId)
                .update();
        jdbcClient.sql("""
                        update latest_items set status = :status, confirmed_at = :now, confirmed_by = :memberId
                        where id = :itemId
                        """)
                .param("status", CONFIRMED)
                .param("now", now)
                .param("memberId", memberId)
                .param("itemId", itemId)
                .update();
    }

    public void deleteItem(long itemId) {
        jdbcClient.sql("delete from latest_items where id = :itemId")
                .param("itemId", itemId)
                .update();
    }

    // 자료를 지워 고를 값이 하나도 남지 않은 항목을 없앤다
    public void deleteItemsWithoutCandidates(long handoverId) {
        jdbcClient.sql("""
                        delete from latest_items i
                        where i.handover_id = :handoverId
                          and not exists (select 1 from latest_candidates c where c.latest_item_id = i.id)
                        """)
                .param("handoverId", handoverId)
                .update();
    }

    public void deleteCandidates(long itemId) {
        jdbcClient.sql("delete from latest_candidates where latest_item_id = :itemId")
                .param("itemId", itemId)
                .update();
    }
}
