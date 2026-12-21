package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import org.springframework.stereotype.Component;

/** JOB-10 이 쓰는 AI 서버 API 구현 */
public final class EvalAiClientImpls {
    private EvalAiClientImpls() {}

    /** IAPI-009 POST /internal/v1/eval-gradings (ai 저장소 eval/feat/grading) */
    @Component
    public static class HttpGrading implements Grading {
        private final AiServerHttp http;

        public HttpGrading(AiServerHttp http) {
            this.http = http;
        }

        public Grade grade(Call call, GradeRequest request) {
            Grade grade = http.post("/internal/v1/eval-gradings", call, request, Grade.class);
            if (grade.score() < 1 || grade.score() > 5 || grade.factJudgements() == null) {
                throw new EvalAiException("AI_OUTPUT_INVALID", false, true, "채점 응답 형식");
            }
            return grade;
        }
    }

    /**
     * IAPI-007 미연결. 베타봇 답 API(권도연)가 생기면 AiServerHttp 로 부르는 구현으로 바꾼다.
     * TODO(IAPI-007 연결) EVAL_PENDING_INTEGRATIONS.md
     */
    @Component
    public static class NotConnectedBetabotAnswers implements BetabotAnswers {
        public Answer answer(Call call, AnswerRequest request) {
            throw EvalAiException.notConnected("IAPI-007");
        }
    }

    /**
     * IAPI-010 미연결. LangSmith 평가 기록 API 가 생기면 AiServerHttp 로 부르는 구현으로 바꾼다.
     * TODO(IAPI-010 연결) EVAL_PENDING_INTEGRATIONS.md
     */
    @Component
    public static class NotConnectedRecording implements Recording {
        public Recorded record(Call call, RecordRequest request) {
            throw EvalAiException.notConnected("IAPI-010");
        }
    }
}
