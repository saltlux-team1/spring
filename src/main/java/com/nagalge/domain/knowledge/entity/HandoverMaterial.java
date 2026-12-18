package com.nagalge.domain.knowledge.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.OffsetDateTime;

@Entity
@Table(name = "handover_materials")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class HandoverMaterial {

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

    @Column(name = "file_dated_at")
    private OffsetDateTime fileDatedAt;

    @Column(name = "storage_path")
    private String storagePath;

    @Column(nullable = false)
    private String status;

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
}
