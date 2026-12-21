package com.nagalge.domain.evaluation.entity;

import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

// 평가 실행 (TBL-024). 진행 중(running)인 실행은 동시에 하나만 있다 (eval_runs_one_running)
@Entity
@Table(name = "eval_runs")
public class EvalRun {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    // 평가 전용 건 (handovers.is_evaluation)
    private Long handoverId;
    private String purpose;
    // graph / compare
    private String searchMode;
    // running → completed / failed / record_failed
    private String status;
    private String failureCode;
    private String langsmithUrl;
    private UUID langsmithRecordId;
    private UUID requestKey;
    // JOB-10 작업자가 실행권을 잡을 때 쓴다
    private UUID leaseToken;
    private OffsetDateTime leaseExpiresAt;
    private boolean recordRetryPending;
    private Long startedBy;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;

    protected EvalRun() {}

    public EvalRun(long handoverId, String purpose, String searchMode, UUID requestKey, long startedBy,
                   OffsetDateTime now) {
        this.handoverId = handoverId;
        this.purpose = purpose;
        this.searchMode = searchMode;
        this.status = "running";
        this.requestKey = requestKey;
        this.startedBy = startedBy;
        this.startedAt = now;
    }

    public Long rawId() { return id; }
    public String id() { return id.toString(); }
    public Long handoverId() { return handoverId; }
    public String purpose() { return purpose; }
    public String searchMode() { return searchMode; }
    public String status() { return status; }
    public String failureCode() { return failureCode; }
    public String langsmithUrl() { return langsmithUrl; }
    public OffsetDateTime startedAt() { return startedAt; }
    public OffsetDateTime finishedAt() { return finishedAt; }
}
