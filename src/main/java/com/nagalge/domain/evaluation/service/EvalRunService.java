package com.nagalge.domain.evaluation.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.EvalRunDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.evaluation.repository.EvalRunRepository;
import com.nagalge.domain.evaluation.repository.GoldenQuestionRepository;
import com.nagalge.global.exception.BusinessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Transactional
public class EvalRunService {
    // 용도별로 사실 등록이 끝나 있어야 하는 문항 수
    static final int DEV_MIN = 100, TEST_MIN = 300;

    private final Sessions sessions;
    private final EvalRunRepository runs;
    private final EvalResultRepository results;
    private final GoldenQuestionRepository questions;
    private final EvalRunDetails details;

    public EvalRunService(Sessions sessions, EvalRunRepository runs, EvalResultRepository results,
                          GoldenQuestionRepository questions, EvalRunDetails details) {
        this.sessions = sessions;
        this.runs = runs;
        this.results = results;
        this.questions = questions;
        this.details = details;
    }

    /** API-057 평가 결과 목록. 결과 행을 모두 읽지 않고 DB 에서 집계한 값으로 만든다 */
    public ListResponse list(String token) {
        sessions.current(token).require("super_admin");
        Map<Long, Progress> progress = new HashMap<>();
        for (var p : results.progressByRun()) {
            progress.put(p.getRunId(), new Progress(p.getDone().intValue(), p.getTotal().intValue()));
        }
        Map<Long, Map<String, ModeTotals>> totals = new HashMap<>();
        for (var t : results.totalsByRunAndMode()) {
            totals.computeIfAbsent(t.getRunId(), id -> new HashMap<>()).put(t.getSearchMode(),
                    new ModeTotals(t.getGraded(), t.getScoreSum(), t.getErrors(), t.getCostUsd()));
        }
        return new ListResponse(runs.findAllByOrderByStartedAtDescIdDesc().stream()
                .map(run -> Run.of(run, progress.getOrDefault(run.rawId(), new Progress(0, 0)),
                        totals.getOrDefault(run.rawId(), Map.of())))
                .toList());
    }

    /** API-058 평가 결과 보기. 저장해 둔 값만 쓰므로 LangSmith 가 열리지 않아도 보인다 */
    public DetailResponse get(String token, String runId) {
        sessions.current(token).require("super_admin");
        EvalRun run = runs.findById(Sessions.parseId(runId)).orElseThrow(() -> new BusinessException(NOT_FOUND));
        return details.of(run, results.findByRunIdOrderByIdAsc(run.rawId()));
    }

    /**
     * API-055 평가 실행. 실행과 문항별·검색 방식별 결과 행(pending)을 한 트랜잭션으로 저장하고 202 를 준다.
     * 실제 답변·채점·기록은 JOB-10 이 진행 중(running) 실행을 잡아서 한다
     */
    public RunResponse start(String token, UUID key, StartRequest body) {
        Member m = sessions.current(token);
        m.require("super_admin");
        return sessions.once(m, "eval-run", key, body, RunResponse.class, () -> begin(m, key, body));
    }

    private RunResponse begin(Member m, UUID key, StartRequest body) {
        runs.lockStart();
        long memberId = Long.parseLong(m.id());
        // 요청 기록(24시간)이 지난 뒤 같은 키로 다시 와도 실행을 두 번 만들지 않는다 (eval_runs_request_key)
        EvalRun same = runs.findByStartedByAndRequestKey(memberId, key);
        if (same != null) {
            if (!same.purpose().equals(body.purpose()) || !same.searchMode().equals(body.searchMode())) {
                throw new BusinessException(IDEMPOTENCY_CONFLICT);
            }
            return new RunResponse(Run.of(same, results.findByRunIdOrderByIdAsc(same.rawId())));
        }
        if (runs.existsByStatus("running")) throw new BusinessException(EVAL_RUNNING);

        // 복사가 끝날 때까지 골든셋 교체(API-051)를 막는다
        questions.lockForCopy();
        if (questions.countByPurposeAndRequiredFactsIsNotNull("dev") < DEV_MIN
                || questions.countByPurposeAndRequiredFactsIsNotNull("test") < TEST_MIN) {
            throw new BusinessException(GOLDEN_SET_SHORT);
        }

        Long handover = runs.findEvaluationHandoverId();
        if (handover == null) handover = runs.createEvaluationHandover();
        EvalRun run = runs.save(new EvalRun(handover, body.purpose(), body.searchMode(), key, memberId,
                sessions.now()));

        List<String> modes = body.searchMode().equals("compare") ? List.of("graph", "vector") : List.of("graph");
        List<EvalResult> rows = new ArrayList<>();
        // 질문·기대 답·사실·정답 구간을 이 실행에 고정한다
        for (GoldenQuestion q : questions.findByPurposeAndRequiredFactsIsNotNullOrderByIdAsc(body.purpose())) {
            for (String mode : modes) rows.add(new EvalResult(run.rawId(), mode, q));
        }
        results.saveAll(rows);
        return new RunResponse(Run.of(run, rows));
    }

    /**
     * API-056 LangSmith 기록 다시 시도. 접수(record_retry_pending)만 저장하고 202 를 준다.
     * 실제 기록은 JOB-11 이 같은 외부 기록 UUID·같은 결과로 한다. 답 생성·채점은 다시 하지 않는다
     */
    public RecordRetryResponse retryRecord(String token, String runId, UUID key) {
        Member m = sessions.current(token);
        m.require("super_admin");
        long id = Sessions.parseId(runId);
        return sessions.once(m, "eval-record-retry", key, new RecordRetryRequest(runId), RecordRetryResponse.class,
                () -> acceptRecordRetry(id, key));
    }

    private RecordRetryResponse acceptRecordRetry(long id, UUID key) {
        EvalRun run = runs.lockById(id);
        if (run == null) throw new BusinessException(NOT_FOUND);
        // 이미 기록이 끝났으면 다시 기록하지 않고 기존 결과를 준다
        if (run.status().equals("completed")) {
            return new RecordRetryResponse(Run.of(run, results.findByRunIdOrderByIdAsc(id)), "already_done");
        }
        // 모든 문항을 처리했고 LangSmith 기록만 실패한 실행만 (JOB-10 은 그때만 record_failed 로 끝낸다)
        if (!run.status().equals("record_failed")) throw new BusinessException(NOT_RETRYABLE);
        // 요청 기록(24시간)이 지난 뒤 같은 키로 다시 오면 새로 접수하지 않고 지금 상태를 준다.
        // JOB-11 이 처리 중이면 접수를 하나로 둔다 (acceptRecordRetry)
        if (!run.recordRetryAcceptedWith(key)) run.acceptRecordRetry(key);
        return new RecordRetryResponse(Run.of(run, results.findByRunIdOrderByIdAsc(id)), null);
    }
}
