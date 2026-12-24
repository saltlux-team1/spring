package com.nagalge.domain.knowledge.dto;

import java.time.OffsetDateTime;
import java.util.List;

public final class MaterialDto {
    private MaterialDto() {}

    public static final long LIMIT_BYTES = 1024L * 1024 * 1024; // 건 합계 1GB

    // outcome: accepted | rejected
    // reason(rejected일 때만): env_file, unsupported_format, empty_file, duplicate, capacity_exceeded, invalid_name
    public record UploadResult(String fileName, String outcome, String materialId, String reason) {}

    public record UploadResponse(List<UploadResult> results, long usedBytes, long limitBytes) {}

    public record FinishCollectionResponse(String materialStatus, long queuedCount) {}

    public record RetryResponse(String materialStatus) {}

    // 파일 정보와 처리 상태만 담는다. 내용·저장 위치는 넣지 않는다
    // status: pending | extracting | masking | indexing | graph_extracting | succeeded | failed
    public record MaterialItem(String id, String fileName, String fileFormat, long sizeBytes, String origin,
                               OffsetDateTime addedAt, String status, String failureCode, boolean originalDeleted) {}

    // pendingCount: [수집 끝내기]를 눌러야 처리되는 '처리 전' 파일 수
    public record MaterialList(String materialStatus, long usedBytes, long limitBytes, long pendingCount,
                               List<MaterialItem> items) {}
}
