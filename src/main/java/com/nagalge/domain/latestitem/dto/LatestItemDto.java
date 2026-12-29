package com.nagalge.domain.latestitem.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** 최신본 확정 API(API-027)의 응답 */
public final class LatestItemDto {
    private LatestItemDto() {}

    public record LatestItemList(
            List<LatestItem> items              // 값이 다른 항목이 없으면 빈 목록
    ) {}

    public record LatestItem(
            String id,
            String label,
            String subject,                     // 거래처 같은 대상. 없으면 ""
            String status,                      // waiting, confirmed, reconfirm
            List<LatestCandidate> candidates
    ) {}

    public record LatestCandidate(
            String id,
            String value,
            LocalDate decidedOn,                // 날짜를 확인할 수 없으면 null
            CandidateSource source,
            boolean proposed,                   // 서버가 최신으로 추천한 값. 추천이 없는 항목은 모두 false
            boolean confirmed
    ) {}

    // 파일 이름과 위치만 담는다. 원문 내용은 넣지 않는다
    public record CandidateSource(
            String fileName,
            String location,
            OffsetDateTime fileDatedAt          // 파일 날짜를 모르면 null
    ) {}
}
