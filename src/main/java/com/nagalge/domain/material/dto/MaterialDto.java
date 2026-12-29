package com.nagalge.domain.material.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** 자료 API(API-020, 021, 023, 024, 025)의 응답 */
public final class MaterialDto {
    public static final long LIMIT_BYTES = 1024L * 1024 * 1024; // 건 합계 1GB

    private MaterialDto() {}

    public record UploadResult(
            String fileName,
            String outcome,                     // accepted, rejected
            String materialId,                  // 거절되면 null
            // env_file, unsupported_format, empty_file, duplicate, capacity_exceeded, invalid_name. 접수되면 null
            String reason
    ) {}

    public record UploadResponse(
            List<UploadResult> results,
            long usedBytes,
            long limitBytes
    ) {}

    public record DeleteResponse(
            String materialId,
            long clearedWorkItemCount,          // 지운 자료만 근거라 비운 작업본 항목 수
            String materialStatus
    ) {}

    public record FinishCollectionResponse(
            String materialStatus,
            long queuedCount
    ) {}

    public record RetryResponse(String materialStatus) {}

    // 파일 정보와 처리 상태만 담는다. 내용과 저장 위치는 넣지 않는다
    public record MaterialItem(
            String id,
            String fileName,
            String fileFormat,
            long sizeBytes,
            String origin,
            OffsetDateTime addedAt,
            String status,                      // HandoverMaterial의 상태값
            String failureCode,                 // 실패하지 않았으면 null
            boolean originalDeleted
    ) {}

    public record MaterialList(
            String materialStatus,
            long usedBytes,
            long limitBytes,
            long pendingCount,                  // [수집 끝내기]를 눌러야 처리되는 '처리 전' 파일 수
            List<MaterialItem> items
    ) {}
}
