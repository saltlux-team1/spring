package com.nagalge.domain.evaluation.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;

// 평가 결과 (TBL-025). 실행·검색 방식·고정 문항마다 한 행.
// 질문·기대 답·사실·정답 구간은 실행 시작 때 골든셋에서 복사해 고정한다
@Getter
@Entity
@Table(name = "eval_results")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EvalResult {
    // result. DB 제약에는 correct, wrong도 있지만 쓰지 않는다
    public static final String PENDING = "pending";
    public static final String GRADED = "graded";
    public static final String ERROR = "error";

    // search_mode
    public static final String GRAPH = "graph";
    public static final String VECTOR = "vector";

    // 채점 만점. 정확도는 점수 평균을 이 값으로 나눈 것이다
    public static final int FULL_SCORE = 5;

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long runId;
    // 골든셋을 다시 올리거나 문항을 지우면 DB 가 NULL 로 바꾸고, 고정한 내용은 남는다.
    // 결과를 저장할 때 지워진 문항 번호를 다시 쓰지 않게 update 에서 뺀다
    @Column(updatable = false)
    private Long goldenQuestionId;
    // graph / vector
    private String searchMode;
    private String question;
    private String expectedAnswer;
    @JdbcTypeCode(SqlTypes.JSON) private String requiredFacts;
    @JdbcTypeCode(SqlTypes.JSON) private String optionalFacts;
    @JdbcTypeCode(SqlTypes.JSON) private String evidenceSpans;
    private String answer;
    // 검색한 조각 위치를 순위순으로 [{"doc_id", "start_char", "end_char"}, ...]
    @JdbcTypeCode(SqlTypes.JSON) private String evidence;
    // pending → graded / error (correct·wrong 은 스키마에만 있음)
    private String result;
    @JdbcTypeCode(SqlTypes.JSON) private String factJudgements;
    private Short score;
    private BigDecimal costUsd;

    public EvalResult(long runId, String searchMode, GoldenQuestion goldenQuestion) {
        this.runId = runId;
        this.goldenQuestionId = goldenQuestion.getId();
        this.searchMode = searchMode;
        this.question = goldenQuestion.getQuestion();
        this.expectedAnswer = goldenQuestion.getExpectedAnswer();
        this.requiredFacts = goldenQuestion.getRequiredFacts();
        this.optionalFacts = goldenQuestion.getOptionalFacts();
        this.evidenceSpans = goldenQuestion.getEvidenceSpans();
        this.evidence = "[]";
        this.result = PENDING;
        this.costUsd = BigDecimal.ZERO;
    }

    public boolean isPending() {
        return result.equals(PENDING);
    }

    /** 답·근거 위치·사실별 판정·점수를 저장한다 */
    public void markGraded(String answer, String evidence, String factJudgements, int score, BigDecimal cost) {
        this.answer = answer;
        this.evidence = evidence;
        this.factJudgements = factJudgements;
        this.score = (short) score;
        this.costUsd = cost;
        this.result = GRADED;
    }

    /** 문항 오류. 받은 데까지(답·근거 위치)는 남긴다 */
    public void markError(String answer, String evidence, BigDecimal cost) {
        this.answer = answer;
        this.evidence = evidence;
        this.costUsd = cost;
        this.result = ERROR;
    }
}
