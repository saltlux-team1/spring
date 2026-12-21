package com.nagalge.domain.knowledge.dto;

import java.util.List;

public final class MaterialDto {
    private MaterialDto() {}

    public static final long LIMIT_BYTES = 1024L * 1024 * 1024; // 건 합계 1GB

    // outcome: accepted | rejected
    // reason(rejected일 때만): env_file, unsupported_format, empty_file, duplicate, capacity_exceeded, invalid_name
    public record UploadResult(String fileName, String outcome, String materialId, String reason) {}

    public record UploadResponse(List<UploadResult> results, long usedBytes, long limitBytes) {}
}
