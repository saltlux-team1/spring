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

    public EvalRunService(Sessions sessions, EvalRunRepository runs, EvalResultRepository results,
                          GoldenQuestionRepository questions) {
        this.sessions = sessions;
        this.runs = runs;
        this.results = results;
        this.questions = questions;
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
}
