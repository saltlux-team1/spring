package com.nagalge.domain.evidence.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 텍스트 조각 (ERD TBL-011 chunks).
 * 조각은 자료 처리(SRC-003)가 만들고 Spring은 근거 찾기(IAPI-012)에서 읽기만 한다.
 * embedding 은 엔티티에 두지 않고 벡터 검색 쿼리에서만 다룬다.
 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "chunks")
public class Chunk {
    @Id
    private Long id;

    // 회사·건 범위. 모든 조회에 두 조건을 붙인다 (DEC-003)
    @Column(name = "company_id", nullable = false)
    private Long companyId;
    @Column(name = "handover_id", nullable = false)
    private Long handoverId;

    // 조각이 나온 자료 (TBL-010). 자료를 지우면 조각도 지워진다
    @Column(name = "material_id", nullable = false)
    private Long materialId;
    @Column(name = "chunk_no", nullable = false)
    private Integer chunkNo;

    // 개인정보를 가린 텍스트
    @Column(nullable = false)
    private String content;
    // 파일 안의 위치(쪽, 시트와 셀, 문단, 슬라이드)
    @Column(nullable = false)
    private String location;

    // 검색 평가용 위치 (EVAL-001). 정답 구간과 같은 기준. 위치를 남기지 않은 조각이면 null
    @Column(name = "doc_id")
    private String docId;
    @Column(name = "start_char")
    private Integer startChar;
    @Column(name = "end_char")
    private Integer endChar;
}
