package com.nagalge.domain.handover.service;

import com.nagalge.domain.handover.repository.CloseJobRepository;
import com.nagalge.domain.handover.repository.CloseJobRepository.CloseJob;

import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * JOB-09 건 종료와 삭제. 종료가 확정된 건의 LangSmith 기록, 파일, 그래프, DB 데이터를 지운다.
 * 작업 행은 건과 함께 지워지므로 성공 상태를 따로 남기지 않는다
 */
@Slf4j
@Component
public class CloseJobWorker {
    // LangSmith는 총 3회까지만 시도한다. 나머지 삭제는 끝날 때까지 다시 한다
    static final int MAX_TRACE_ATTEMPTS = 3;

    // jobs.payload의 traces 값. LangSmith 단계가 어떻게 끝났는지 남긴다
    private static final String TRACES_DELETED = "deleted";
    private static final String TRACES_FAILED = "failed";

    private static final String GRAPH_STORE_UNAVAILABLE = "GRAPH_STORE_UNAVAILABLE";
    private static final String STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE";

    private static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(30);
    private static final Duration SECOND_RETRY_DELAY = Duration.ofMinutes(2);
    private static final Duration LATER_RETRY_DELAY = Duration.ofMinutes(10);

    private final CloseJobRepository closeJobRepository;
    private final TraceDeletionClient traceDeletionClient;
    private final CasePurge casePurge;
    private final Duration lease;

    /** lease(맡은 시간)는 LangSmith 응답 제한(60초)보다 길어야 한다 */
    public CloseJobWorker(
            CloseJobRepository closeJobRepository,
            TraceDeletionClient traceDeletionClient,
            CasePurge casePurge,
            @Value("${nagalge.close.lease:5m}") Duration lease
    ) {
        this.closeJobRepository = closeJobRepository;
        this.traceDeletionClient = traceDeletionClient;
        this.casePurge = casePurge;
        this.lease = lease;
    }

    /** 건 하나를 지운다. 지울 건이 없으면 false */
    public boolean runNext() {
        Optional<CloseJob> job = closeJobRepository.claimNext(lease);
        job.ifPresent(this::run);

        return job.isPresent();
    }

    private void run(CloseJob job) {
        try {
            if (!job.tracesHandled() && !deleteTraces(job)) return;
            casePurge.purge(Long.toString(job.companyId()), Long.toString(job.handoverId()), job.closeReason());
            log.info("종료한 건을 지웠어요: companyId={}, handoverId={}", job.companyId(), job.handoverId());
        } catch (RuntimeException e) {
            // 오류 문구에 자료 내용이 섞일 수 있어 종류만 남긴다
            retry(job, toErrorCode(e), e.getClass().getName());
        }
    }

    // 다음 단계로 넘어가도 되면 true
    private boolean deleteTraces(CloseJob job) {
        String traceId = "close-" + job.id() + "-" + job.attempts();

        try {
            int count = traceDeletionClient.delete(
                    Long.toString(job.companyId()), Long.toString(job.handoverId()), traceId);
            log.info("LangSmith 기록 삭제를 접수했어요: handoverId={}, count={}", job.handoverId(), count);
        } catch (TraceDeletionException e) {
            if (shouldRetryTraces(job, e)) {
                retry(job, e.code(), traceId);
                return false;
            }
            // 운영자가 이 번호들로 남은 기록을 찾아 지운다 (DEC-019)
            log.error("LangSmith 기록을 지우지 못했어요. 직접 지워 주세요: companyId={}, handoverId={}, traceId={}, code={}",
                    job.companyId(), job.handoverId(), traceId, e.code());
            return finishTraces(job, TRACES_FAILED);
        }

        return finishTraces(job, TRACES_DELETED);
    }

    // 서버를 끄는 중이면 횟수와 상관없이 retry가 작업을 돌려놓는다
    private boolean shouldRetryTraces(CloseJob job, TraceDeletionException e) {
        if (Thread.currentThread().isInterrupted()) return true;

        return e.retryable() && job.attempts() < MAX_TRACE_ATTEMPTS;
    }

    // 다른 서버가 작업을 이어받았으면 false
    private boolean finishTraces(CloseJob job, String result) {
        if (closeJobRepository.finishTraces(job, result, lease)) return true;

        log.info("다른 서버가 종료 작업을 이어받았어요: handoverId={}", job.handoverId());
        return false;
    }

    private void retry(CloseJob job, String code, String detail) {
        if (Thread.interrupted()) {
            releaseInterrupted(job);
            return;
        }

        Duration delay = toRetryDelay(job.attempts());
        log.warn("종료한 건을 지우지 못해 다시 시도할게요: companyId={}, handoverId={}, code={}, {}번째 시도, {} 뒤, {}",
                job.companyId(), job.handoverId(), code, job.attempts(), delay, detail);
        closeJobRepository.retryLater(job, delay, code);
    }

    // 서버를 끄는 중이면 작업을 돌려놓는다. 중단 표시가 있으면 DB에 연결하지 못해, 지운 채로 저장하고 다시 켠다
    private void releaseInterrupted(CloseJob job) {
        try {
            closeJobRepository.release(job);
        } finally {
            Thread.currentThread().interrupt();
        }
    }

    // 30초, 2분, 그다음부터 10분
    static Duration toRetryDelay(int attempts) {
        if (attempts <= 1) return FIRST_RETRY_DELAY;
        if (attempts == 2) return SECOND_RETRY_DELAY;

        return LATER_RETRY_DELAY;
    }

    private static String toErrorCode(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof Neo4jException) return GRAPH_STORE_UNAVAILABLE;
        }

        return STORAGE_UNAVAILABLE;
    }
}
