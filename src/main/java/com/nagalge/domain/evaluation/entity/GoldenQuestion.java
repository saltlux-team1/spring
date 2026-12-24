package com.nagalge.domain.evaluation.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;

// 골든셋 문항 (TBL-023). 사실·정답 구간은 jsonb 원문을 그대로 담는다
@Entity
@Table(name = "golden_questions")
public class GoldenQuestion {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String purpose;
    private String question;
    private String expectedAnswer;
    // 빈칸이 아닌 문자열 1개 이상의 배열
    @JdbcTypeCode(SqlTypes.JSON) private String requiredFacts;
    // 빈칸이 아닌 문자열 배열. 없으면 []
    @JdbcTypeCode(SqlTypes.JSON) private String optionalFacts;
    // [{"doc_id": "...", "start_char": 0, "end_char": 10}, ...]
    @JdbcTypeCode(SqlTypes.JSON) private String evidenceSpans;
    private OffsetDateTime updatedAt;

    protected GoldenQuestion() {}

    public GoldenQuestion(String purpose, String question, String expectedAnswer, String requiredFacts,
                          String optionalFacts, String evidenceSpans, OffsetDateTime now) {
        this.purpose = purpose;
        this.question = question;
        this.expectedAnswer = expectedAnswer;
        this.requiredFacts = requiredFacts;
        this.optionalFacts = optionalFacts;
        this.evidenceSpans = evidenceSpans;
        this.updatedAt = now;
    }

    /** API-053. 용도는 바꾸지 않는다. 사실만 고쳐도 변경 시각을 새로 적는다 */
    public void edit(String question, String expectedAnswer, String requiredFacts, String optionalFacts,
                     String evidenceSpans, OffsetDateTime now) {
        this.question = question;
        this.expectedAnswer = expectedAnswer;
        this.requiredFacts = requiredFacts;
        this.optionalFacts = optionalFacts;
        this.evidenceSpans = evidenceSpans;
        this.updatedAt = now;
    }

    public String id() { return id.toString(); }
    public String purpose() { return purpose; }
    public String question() { return question; }
    public String expectedAnswer() { return expectedAnswer; }
    public String requiredFacts() { return requiredFacts; }
    public String optionalFacts() { return optionalFacts; }
    public String evidenceSpans() { return evidenceSpans; }
    public OffsetDateTime updatedAt() { return updatedAt; }
}
