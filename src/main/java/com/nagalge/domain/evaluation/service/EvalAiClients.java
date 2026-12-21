package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;

/**
 * JOB-10 이 부르는 AI 서버 API. 실패하면 {@link EvalAiException} 을 던진다.
 * 구현은 빈 하나씩 둔다. 연결 전인 IAPI-007·010 은 NotConnected* 구현이 들어 있다.
 */
public final class EvalAiClients {
    private EvalAiClients() {}

    /** IAPI-007 베타봇 답 만들기 (+ IAPI-012 근거 검색). 권도연 담당 */
    public interface BetabotAnswers {
        Answer answer(Call call, AnswerRequest request);
    }

    /** IAPI-009 평가 채점 */
    public interface Grading {
        Grade grade(Call call, GradeRequest request);
    }

    /** IAPI-010 LangSmith 평가 기록 */
    public interface Recording {
        Recorded record(Call call, RecordRequest request);
    }
}
