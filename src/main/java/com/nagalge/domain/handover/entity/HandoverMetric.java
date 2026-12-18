package com.nagalge.domain.handover.entity;

import com.nagalge.global.config.IdConverter;

import java.time.OffsetDateTime;

import jakarta.persistence.*;

// 건을 지운 뒤에도 남기는 지표용 숫자 (TBL-028). 횟수 칸은 기본값 0을 쓴다
@Entity
@Table(name = "handover_metrics")
public class HandoverMetric {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @Convert(converter = IdConverter.class) private String handoverId;
    private OffsetDateTime openedAt;
    private OffsetDateTime firstApprovedAt;
    private OffsetDateTime closedAt;

    protected HandoverMetric() {}

    public HandoverMetric(String companyId, String handoverId, OffsetDateTime openedAt,
                          OffsetDateTime firstApprovedAt, OffsetDateTime closedAt) {
        this.companyId = companyId;
        this.handoverId = handoverId;
        this.openedAt = openedAt;
        this.firstApprovedAt = firstApprovedAt;
        this.closedAt = closedAt;
    }
}
