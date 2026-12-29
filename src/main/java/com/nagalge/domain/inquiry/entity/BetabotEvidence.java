package com.nagalge.domain.inquiry.entity;

import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceKind;
import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceRef;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 베타봇 근거 (TBL-021). 현재 AI 서버와 약속한 근거 종류는 승인본 항목(approved_item)과 자료 조각(chunk)을 지원한다. */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "betabot_evidences")
public class BetabotEvidence {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long companyId;
    private Long handoverId;
    @ManyToOne(optional = false, fetch = FetchType.LAZY)
    private BetabotMessage message;
    private Integer evidenceNo;
    private Long chunkId;       // 근거가 자료 조각일 때만 있다. 아니면 null
    private Long questionId;    // 근거가 승인본 항목일 때만 있다. 아니면 null

    BetabotEvidence(BetabotMessage message, int evidenceNo, EvidenceRef ref) {
        this.companyId = message.getCompanyId();
        this.handoverId = message.getHandoverId();
        this.message = message;
        this.evidenceNo = evidenceNo;
        switch (ref.kind()) {
            case chunk -> this.chunkId = Long.valueOf(ref.id());
            case approved_item -> this.questionId = Long.valueOf(ref.id());     // 승인본의 문항 번호
        }
    }

    public EvidenceRef reference() {
        if (chunkId != null) return new EvidenceRef(EvidenceKind.chunk, chunkId.toString());
        if (questionId != null) return new EvidenceRef(EvidenceKind.approved_item, questionId.toString());

        return null;
    }
}
