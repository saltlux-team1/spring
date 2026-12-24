package com.nagalge.domain.evaluation.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;

// 평가 결과 (TBL-025). 실행·검색 방식·고정 문항마다 한 행.
// 질문·기대 답·사실·정답 구간은 실행 시작 때 골든셋에서 복사해 고정한다
@Entity
@Table(name = "eval_results")
public class EvalResult {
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

    protected EvalResult() {}

    public EvalResult(long runId, String searchMode, GoldenQuestion q) {
        this.runId = runId;
        this.goldenQuestionId = Long.valueOf(q.id());
        this.searchMode = searchMode;
        this.question = q.question();
        this.expectedAnswer = q.expectedAnswer();
        this.requiredFacts = q.requiredFacts();
        this.optionalFacts = q.optionalFacts();
        this.evidenceSpans = q.evidenceSpans();
        this.evidence = "[]";
        this.result = "pending";
        this.costUsd = BigDecimal.ZERO;
    }

    public String id() { return id.toString(); }
    public Long runId() { return runId; }
    public String searchMode() { return searchMode; }
    public String question() { return question; }
    public String result() { return result; }
    public Short score() { return score; }
    public BigDecimal costUsd() { return costUsd; }
    public Long rawId() { return id; }
    public String expectedAnswer() { return expectedAnswer; }
    public String requiredFacts() { return requiredFacts; }
    public String optionalFacts() { return optionalFacts; }
    public String evidenceSpans() { return evidenceSpans; }
    public String answer() { return answer; }
    public String evidence() { return evidence; }
    public String factJudgements() { return factJudgements; }

    public boolean pending() {
        return result.equals("pending");
    }

    /** 답·근거 위치·사실별 판정·점수를 저장한다 */
    public void graded(String answer, String evidence, String factJudgements, int score, BigDecimal cost) {
        this.answer = answer;
        this.evidence = evidence;
        this.factJudgements = factJudgements;
        this.score = (short) score;
        this.costUsd = cost;
        this.result = "graded";
    }

    /** 문항 오류. 받은 데까지(답·근거 위치)는 남긴다 */
    public void failed(String answer, String evidence, BigDecimal cost) {
        this.answer = answer;
        this.evidence = evidence;
        this.costUsd = cost;
        this.result = "error";
    }
}
