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
    public UUID langsmithRecordId() { return langsmithRecordId; }
    public UUID leaseToken() { return leaseToken; }

    /** JOB-10 이 실행권을 잡고 있는지 */
    public boolean heldBy(UUID lease) {
        return status.equals("running") && lease.equals(leaseToken);
    }

    public void renew(OffsetDateTime until) {
        leaseExpiresAt = until;
    }

    /** 외부(LangSmith) 기록 UUID 는 처음 한 번만 정하고 다시 기록할 때도 같은 값을 쓴다 */
    public UUID recordId() {
        if (langsmithRecordId == null) langsmithRecordId = UUID.randomUUID();
        return langsmithRecordId;
    }

    public void complete(String url, OffsetDateTime now) {
        finish("completed", null, now);
        langsmithUrl = url;
    }

    /** 채점은 끝났고 LangSmith 기록만 실패. API-056(JOB-11)으로 다시 기록한다 */
    public void recordFailed(String code, OffsetDateTime now) {
        finish("record_failed", code, now);
    }

    /** 전체 진행 불가 (인증·설정·미연결) */
    public void fail(String code, OffsetDateTime now) {
        finish("failed", code, now);
    }

    private void finish(String status, String code, OffsetDateTime now) {
        this.status = status;
        this.failureCode = code;
        this.finishedAt = now;
        this.leaseToken = null;
        this.leaseExpiresAt = null;
    }
}
