package com.nagalge.domain.evaluation.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.EvalRunDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.entity.EvalRun;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import com.nagalge.domain.evaluation.repository.EvalResultRepository;
import com.nagalge.domain.evaluation.repository.EvalResultRepository.RunModeTotals;
import com.nagalge.domain.evaluation.repository.EvalResultRepository.RunProgress;
import com.nagalge.domain.evaluation.repository.EvalRunRepository;
import com.nagalge.domain.evaluation.repository.GoldenQuestionRepository;
import com.nagalge.global.exception.BusinessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** 평가 실행과 결과 (API-055~058). 답변·채점·기록은 JOB-10과 JOB-11이 한다 */
@Service
@Transactional
public class EvalRunService {
    // 용도별로 사실 등록이 끝나 있어야 하는 문항 수
    static final int DEV_MIN = 100;
    static final int TEST_MIN = 300;

    private static final String SUPER_ADMIN = "super_admin";
    // 이미 기록이 끝난 실행에 다시 시도를 눌렀을 때의 안내 (API-056)
    private static final String ALREADY_DONE = "already_done";

    private final Sessions sessions;
    private final EvalRunRepository evalRunRepository;
    private final EvalResultRepository evalResultRepository;
    private final GoldenQuestionRepository goldenQuestionRepository;
    private final EvalRunDetails evalRunDetails;

    public EvalRunService(
            Sessions sessions,
            EvalRunRepository evalRunRepository,
            EvalResultRepository evalResultRepository,
            GoldenQuestionRepository goldenQuestionRepository,
            EvalRunDetails evalRunDetails
    ) {
        this.sessions = sessions;
        this.evalRunRepository = evalRunRepository;
        this.evalResultRepository = evalResultRepository;
        this.goldenQuestionRepository = goldenQuestionRepository;
        this.evalRunDetails = evalRunDetails;
    }

    /** API-057 평가 결과 목록. 결과 행을 모두 읽지 않고 DB 에서 집계한 값으로 만든다 */
    public ListResponse list(String token) {
        sessions.current(token).require(SUPER_ADMIN);
        Map<Long, Progress> progress = findProgressByRun();
        Map<Long, Map<String, ModeTotals>> totals = findTotalsByRun();

        return new ListResponse(evalRunRepository.findAllByOrderByStartedAtDescIdDesc().stream()
                .map(run -> Run.of(
                        run,
                        progress.getOrDefault(run.getId(), new Progress(0, 0)),
                        totals.getOrDefault(run.getId(), Map.of())))
                .toList());
    }

    private Map<Long, Progress> findProgressByRun() {
        Map<Long, Progress> progress = new HashMap<>();
        for (RunProgress row : evalResultRepository.findProgressByRun()) {
            progress.put(row.getRunId(), new Progress(row.getDone().intValue(), row.getTotal().intValue()));
        }

        return progress;
    }

    // 실행 ID → 검색 방식 → 합계
    private Map<Long, Map<String, ModeTotals>> findTotalsByRun() {
        Map<Long, Map<String, ModeTotals>> totals = new HashMap<>();
        for (RunModeTotals row : evalResultRepository.findTotalsByRunAndMode()) {
            var modeTotals = new ModeTotals(row.getGraded(), row.getScoreSum(), row.getErrors(), row.getCostUsd());
            totals.computeIfAbsent(row.getRunId(), runId -> new HashMap<>()).put(row.getSearchMode(), modeTotals);
        }

        return totals;
    }

    /** API-058 평가 결과 보기. 저장해 둔 값만 쓰므로 LangSmith 가 열리지 않아도 보인다 */
    public DetailResponse get(String token, String runId) {
        sessions.current(token).require(SUPER_ADMIN);
        EvalRun run = evalRunRepository.findById(Sessions.parseId(runId))
                .orElseThrow(() -> new BusinessException(NOT_FOUND));

        return evalRunDetails.toDetail(run, evalResultRepository.findByRunIdOrderByIdAsc(run.getId()));
    }

    /**
     * API-055 평가 실행. 실행과 문항별·검색 방식별 결과 행(pending)을 한 트랜잭션으로 저장하고 202 를 준다.
     * 실제 답변·채점·기록은 JOB-10 이 진행 중(running) 실행을 잡아서 한다
     */
    public RunResponse start(String token, UUID key, StartRequest body) {
        Member member = sessions.current(token);
        member.require(SUPER_ADMIN);
        return sessions.once(member, "eval-run", key, body, RunResponse.class, () -> startNew(member, key, body));
    }

    private RunResponse startNew(Member member, UUID key, StartRequest body) {
        evalRunRepository.lockStart();
        long memberId = Long.parseLong(member.id());
        // 요청 기록(24시간)이 지난 뒤 같은 키로 다시 와도 실행을 두 번 만들지 않는다 (eval_runs_request_key)
        Optional<EvalRun> same = evalRunRepository.findByStartedByAndRequestKey(memberId, key);
        if (same.isPresent()) return toSameRunResponse(same.get(), body);
        if (evalRunRepository.existsByStatus(EvalRun.RUNNING)) throw new BusinessException(EVAL_RUNNING);

        // 복사가 끝날 때까지 골든셋 교체(API-051)를 막는다
        goldenQuestionRepository.lockForCopy();
        checkGoldenSetReady();

        Long evaluationHandoverId = evalRunRepository.findEvaluationHandoverId()
                .orElseGet(evalRunRepository::createEvaluationHandover);
        EvalRun run = evalRunRepository.save(new EvalRun(
                evaluationHandoverId, body.purpose(), body.searchMode(), key, memberId, sessions.now()));

        return new RunResponse(Run.of(run, createResults(run)));
    }

    private RunResponse toSameRunResponse(EvalRun same, StartRequest body) {
        if (!same.getPurpose().equals(body.purpose()) || !same.getSearchMode().equals(body.searchMode())) {
            throw new BusinessException(IDEMPOTENCY_CONFLICT);
        }

        return new RunResponse(Run.of(same, evalResultRepository.findByRunIdOrderByIdAsc(same.getId())));
    }

    private void checkGoldenSetReady() {
        if (goldenQuestionRepository.countByPurposeAndRequiredFactsIsNotNull(GoldenQuestion.DEV) < DEV_MIN
                || goldenQuestionRepository.countByPurposeAndRequiredFactsIsNotNull(GoldenQuestion.TEST) < TEST_MIN) {
            throw new BusinessException(GOLDEN_SET_SHORT);
        }
    }

    // 질문·기대 답·사실·정답 구간을 이 실행에 고정한다
    private List<EvalResult> createResults(EvalRun run) {
        List<String> modes = EvalRun.toResultModes(run.getSearchMode());
        List<GoldenQuestion> goldenQuestions =
                goldenQuestionRepository.findByPurposeAndRequiredFactsIsNotNullOrderByIdAsc(run.getPurpose());

        List<EvalResult> results = new ArrayList<>();
        for (GoldenQuestion goldenQuestion : goldenQuestions) {
            for (String mode : modes) {
                results.add(new EvalResult(run.getId(), mode, goldenQuestion));
            }
        }
        evalResultRepository.saveAll(results);

        return results;
    }

    /**
     * API-056 LangSmith 기록 다시 시도. 접수(record_retry_pending)만 저장하고 202 를 준다.
     * 실제 기록은 JOB-11 이 같은 외부 기록 UUID·같은 결과로 한다. 답 생성·채점은 다시 하지 않는다
     */
    public RecordRetryResponse retryRecord(String token, String runId, UUID key) {
        Member member = sessions.current(token);
        member.require(SUPER_ADMIN);
        long id = Sessions.parseId(runId);

        return sessions.once(member, "eval-record-retry", key, new RecordRetryRequest(runId), RecordRetryResponse.class,
                () -> acceptRecordRetry(id, key));
    }

    private RecordRetryResponse acceptRecordRetry(long id, UUID key) {
        EvalRun run = evalRunRepository.lockById(id).orElseThrow(() -> new BusinessException(NOT_FOUND));
        // 이미 기록이 끝났으면 다시 기록하지 않고 기존 결과를 준다
        if (run.getStatus().equals(EvalRun.COMPLETED)) {
            return toRecordRetryResponse(run, ALREADY_DONE);
        }
        // 모든 문항을 처리했고 LangSmith 기록만 실패한 실행만 (JOB-10 은 그때만 record_failed 로 끝낸다)
        if (!run.getStatus().equals(EvalRun.RECORD_FAILED)) throw new BusinessException(NOT_RETRYABLE);
        // 요청 기록(24시간)이 지난 뒤 같은 키로 다시 오면 새로 접수하지 않고 지금 상태를 준다.
        // JOB-11 이 처리 중이면 접수를 하나로 둔다 (acceptRecordRetry)
        if (!run.recordRetryAcceptedWith(key)) run.acceptRecordRetry(key);

        return toRecordRetryResponse(run, null);
    }

    private RecordRetryResponse toRecordRetryResponse(EvalRun run, String notice) {
        return new RecordRetryResponse(
                Run.of(run, evalResultRepository.findByRunIdOrderByIdAsc(run.getId())), notice);
    }
}
