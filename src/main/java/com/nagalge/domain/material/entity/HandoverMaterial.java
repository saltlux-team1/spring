package com.nagalge.domain.material.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.OffsetDateTime;

/** 건에 올린 자료 (TBL-010) */
@Entity
@Table(name = "handover_materials")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class HandoverMaterial {
    // 처리 상태. 이 순서대로 바뀐다
    public static final String PENDING = "pending";
    public static final String EXTRACTING = "extracting";
    public static final String MASKING = "masking";
    public static final String INDEXING = "indexing";
    public static final String GRAPH_EXTRACTING = "graph_extracting";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    private static final String ORIGIN_UPLOAD = "upload";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "company_id", nullable = false)
    private Long companyId;

    @Column(name = "handover_id", nullable = false)
    private Long handoverId;

    @Column(nullable = false)
    private String origin; // upload, google_drive

    @Column(name = "file_name", nullable = false)
    private String fileName;

    @Column(name = "file_format", nullable = false)
    private String fileFormat;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(name = "content_hash", nullable = false)
    private String contentHash;

    // 파일에 적힌 날짜. 처리하기 전이거나 파일에 날짜가 없으면 null
    @Column(name = "file_dated_at")
    private OffsetDateTime fileDatedAt;

    // 원본을 지운 뒤에는 null
    @Column(name = "storage_path")
    private String storagePath;

    @Column(nullable = false)
    private String status;

    // 실패하지 않았으면 null
    @Column(name = "failure_code")
    private String failureCode;

    @Column(name = "added_by", nullable = false)
    private Long addedBy;

    @Column(name = "added_at", nullable = false, insertable = false, updatable = false)
    private OffsetDateTime addedAt;

    @Column(name = "original_deleted_at")
    private OffsetDateTime originalDeletedAt;

    @Column(name = "replaces_material_id")
    private Long replacesMaterialId;

    public static HandoverMaterial uploaded(
            Long companyId,
            Long handoverId,
            Long addedBy,
            String fileName,
            String fileFormat,
            long sizeBytes,
            String contentHash,
            String storagePath,
            Long replacesMaterialId             // 실패한 자료를 바꾼 것이 아니면 null
    ) {
        HandoverMaterial material = new HandoverMaterial();
        material.companyId = companyId;
        material.handoverId = handoverId;
        material.addedBy = addedBy;
        material.origin = ORIGIN_UPLOAD;
        material.fileName = fileName;
        material.fileFormat = fileFormat;
        material.sizeBytes = sizeBytes;
        material.contentHash = contentHash;
        material.storagePath = storagePath;
        material.status = PENDING;
        material.replacesMaterialId = replacesMaterialId;
        return material;
    }
}
