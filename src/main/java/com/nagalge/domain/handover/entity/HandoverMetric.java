package com.nagalge.domain.handover.entity;

import com.nagalge.global.config.IdConverter;

import java.time.OffsetDateTime;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 건을 지운 뒤에도 남기는 지표용 숫자 (TBL-028). 행은 HandoverMetricRepository.capture로 넣는다 */
@Getter
@Entity
@Table(name = "handover_metrics")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class HandoverMetric {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @Convert(converter = IdConverter.class) private String handoverId;
    private OffsetDateTime openedAt;
    private OffsetDateTime firstApprovedAt;
    private OffsetDateTime closedAt;
}
