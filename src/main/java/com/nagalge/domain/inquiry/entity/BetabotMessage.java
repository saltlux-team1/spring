package com.nagalge.domain.inquiry.entity;

import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceRef;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 베타봇 대화 (TBL-020). 질문 하나와 그 답이 한 행이다 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "betabot_messages")
public class BetabotMessage {
    public static final String ANSWERED = "answered";
    public static final String UNKNOWN = "unknown";
    public static final String OUT_OF_SCOPE = "out_of_scope";
    public static final String ERROR = "error";     // AI 장애. 화면에 보이지 않고, 같은 질문을 다시 보내면 답으로 바뀐다

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long companyId;
    private Long handoverId;
    private Long memberId;
    private Long documentId;                        // 질문을 받을 때의 최신 승인본
    private UUID clientQuestionId;
    private String question;
    private String answer;                          // 모름, 업무 밖, 오류면 null
    private String result;
    private Integer responseMs;                     // 오류면 null
    private OffsetDateTime askedAt;

    @OneToMany(mappedBy = "message", cascade = CascadeType.ALL)
    @OrderBy("evidenceNo")
    private List<BetabotEvidence> evidences = new ArrayList<>();

    /** 질문만 있는 상태로 만든다. 답이나 오류는 finish 로 채운다 */
    public BetabotMessage(Long companyId, Long handoverId, Long memberId, UUID clientQuestionId, String question) {
        this.companyId = companyId;
        this.handoverId = handoverId;
        this.memberId = memberId;
        this.clientQuestionId = clientQuestionId;
        this.question = question;
    }

    /** 답이나 오류를 채운다. 오류로 남은 행을 다시 답할 때도 쓴다 */
    public void finish(Long documentId, OffsetDateTime askedAt, String result, String answer, Integer responseMs) {
        this.documentId = documentId;
        this.askedAt = askedAt;
        this.result = result;
        this.answer = answer;
        this.responseMs = responseMs;
    }

    /** 답에 쓴 근거를 더한다. 답을 저장할 때 같이 저장된다 */
    public void addEvidence(int no, EvidenceRef ref) {
        evidences.add(new BetabotEvidence(this, no, ref));
    }

    /** AI 장애로 답하지 못한 질문인지. 이때만 같은 질문을 다시 답할 수 있다 */
    public boolean isFailed() {

        return ERROR.equals(result);
    }
}
