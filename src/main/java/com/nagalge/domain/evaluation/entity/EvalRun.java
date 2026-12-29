package com.nagalge.domain.evaluation.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

// 평가 실행 (TBL-024). 진행 중(running)인 실행은 동시에 하나만 있다 (eval_runs_one_running)
@Getter
@Entity
@Table(name = "eval_runs")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EvalRun {
    // status
    public static final String RUNNING = "running";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";
    public static final String RECORD_FAILED = "record_failed";   // 채점은 끝났고 LangSmith 기록만 실패

    // search_mode. compare는 문항마다 graph와 vector를 모두 평가한다
    public static final String GRAPH = "graph";
    public static final String COMPARE = "compare";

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
    // JOB-10·JOB-11 작업자가 실행권을 잡을 때 쓴다
    private UUID leaseToken;
    private OffsetDateTime leaseExpiresAt;
    // API-056 이 기록 재시도를 접수함. JOB-11 이 처리하면 false
    private boolean recordRetryPending;
    // API-056 이 받은 요청 키. 요청 기록(24시간)이 지난 뒤 같은 키로 다시 와도 두 번 접수하지 않는다
    @JdbcTypeCode(SqlTypes.ARRAY)
    private UUID[] recordRetryKeys = new UUID[0];
    private Long startedBy;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;

    public EvalRun(long handoverId, String purpose, String searchMode, UUID requestKey, long startedBy,
                   OffsetDateTime now) {
        this.handoverId = handoverId;
        this.purpose = purpose;
        this.searchMode = searchMode;
        this.status = RUNNING;
        this.requestKey = requestKey;
        this.startedBy = startedBy;
        this.startedAt = now;
    }

    /** 결과 행을 만들 검색 방식 */
    public static List<String> toResultModes(String searchMode) {
        return searchMode.equals(COMPARE) ? List.of(EvalResult.GRAPH, EvalResult.VECTOR) : List.of(EvalResult.GRAPH);
    }

    /** JOB-10 이 실행권을 잡고 있는지 */
    public boolean heldBy(UUID lease) {
        return status.equals(RUNNING) && lease.equals(leaseToken);
    }

    /** API-056 이 이 요청 키로 이미 접수했는지 */
    public boolean recordRetryAcceptedWith(UUID key) {
        return Arrays.asList(recordRetryKeys).contains(key);
    }

    /**
     * API-056 기록 재시도 접수. 이미 접수돼 JOB-11 이 처리 중이면 키만 남기고 다시 접수하지 않는다.
     * 상태는 JOB-11 이 끝낼 때까지 record_failed 그대로다
     */
    public void acceptRecordRetry(UUID key) {
        recordRetryPending = true;
        if (!recordRetryAcceptedWith(key)) {
            recordRetryKeys = Arrays.copyOf(recordRetryKeys, recordRetryKeys.length + 1);
            recordRetryKeys[recordRetryKeys.length - 1] = key;
        }
    }

    /** JOB-11 이 기록 재시도 실행권을 잡고 있는지 */
    public boolean heldForRecordBy(UUID lease) {
        return status.equals(RECORD_FAILED) && recordRetryPending && lease.equals(leaseToken);
    }

    public void extendLease(OffsetDateTime until) {
        leaseExpiresAt = until;
    }

    /** 외부(LangSmith) 기록 UUID 는 처음 한 번만 정하고 다시 기록할 때도 같은 값을 쓴다 */
    public UUID assignRecordId() {
        if (langsmithRecordId == null) langsmithRecordId = UUID.randomUUID();
        return langsmithRecordId;
    }

    public void complete(String url, OffsetDateTime now) {
        finish(COMPLETED, null, now);
        langsmithUrl = url;
    }

    /** 채점은 끝났고 LangSmith 기록만 실패. API-056(JOB-11)으로 다시 기록한다 */
    public void recordFailed(String code, OffsetDateTime now) {
        finish(RECORD_FAILED, code, now);
    }

    /**
     * JOB-11 기록 재시도 성공. 평가 결과·종료 시각은 그대로 두고 상태와 주소만 바꾼다
     * (채점을 다시 하지 않았으므로 finished_at 은 처음 끝낸 시각이다)
     */
    public void recordRetried(String url) {
        status = COMPLETED;
        failureCode = null;
        langsmithUrl = url;
        endRecordRetry();
    }

    /** JOB-11 기록 재시도도 실패. record_failed 를 유지하고 실패 코드만 바꾼다. API-056 으로 다시 접수할 수 있다 */
    public void recordRetryFailed(String code) {
        failureCode = code;
        endRecordRetry();
    }

    private void endRecordRetry() {
        recordRetryPending = false;
        leaseToken = null;
        leaseExpiresAt = null;
    }

    /** 전체 진행 불가 (인증·설정·미연결) */
    public void fail(String code, OffsetDateTime now) {
        finish(FAILED, code, now);
    }

    private void finish(String status, String code, OffsetDateTime now) {
        this.status = status;
        this.failureCode = code;
        this.finishedAt = now;
        this.leaseToken = null;
        this.leaseExpiresAt = null;
    }
}
