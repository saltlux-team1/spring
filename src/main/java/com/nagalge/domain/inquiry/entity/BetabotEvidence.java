package com.nagalge.domain.inquiry.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/* 베타봇 근거 (TBL-021). 인수인계서 항목과 문의 답변 근거는 해당 기능이 생긴 뒤 추가한다 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "betabot_evidences")
public class BetabotEvidence {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long companyId;
    private Long handoverId;
    @ManyToOne(optional = false, fetch = FetchType.LAZY)
    private BetabotMessage message;
    private Integer evidenceNo;
    private Long chunkId;

    BetabotEvidence(BetabotMessage message, int evidenceNo, Long chunkId) {
        this.companyId = message.getCompanyId();
        this.handoverId = message.getHandoverId();
        this.message = message;
        this.evidenceNo = evidenceNo;
        this.chunkId = chunkId;
    }
}
