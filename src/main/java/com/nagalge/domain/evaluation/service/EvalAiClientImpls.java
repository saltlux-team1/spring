package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import org.springframework.stereotype.Component;

/** JOB-10·JOB-11 이 쓰는 AI 서버 API 구현 */
public final class EvalAiClientImpls {
    private static final String EVAL_GRADINGS_URI = "/internal/v1/eval-gradings";
    private static final String EVAL_RECORDS_URI = "/internal/v1/eval-records";
    private static final String AI_OUTPUT_INVALID = "AI_OUTPUT_INVALID";
    private static final int MIN_SCORE = 1;

    private EvalAiClientImpls() {}

    /** IAPI-009 POST /internal/v1/eval-gradings (ai 저장소 eval/feat/grading) */
    @Component
    public static class HttpGrading implements Grading {
        private final AiServerHttp aiServerHttp;

        public HttpGrading(AiServerHttp aiServerHttp) {
            this.aiServerHttp = aiServerHttp;
        }

        @Override
        public Grade grade(Call call, GradeRequest request) {
            Grade grade = aiServerHttp.post(EVAL_GRADINGS_URI, call, request, Grade.class);
            boolean scored = MIN_SCORE <= grade.score() && grade.score() <= EvalResult.FULL_SCORE;
            if (!scored || grade.factJudgements() == null) {
                throw new EvalAiException(AI_OUTPUT_INVALID, false, true, "채점 응답 형식");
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
        @Override
        public Answer answer(Call call, AnswerRequest request) {
            throw EvalAiException.notConnected("IAPI-007");
        }
    }

    /**
     * IAPI-010 POST /internal/v1/eval-records (ai 저장소 eval/feat/langsmith_record).
     * 같은 recordId 로 다시 불러도 AI 서버가 같은 LangSmith 기록의 주소를 돌려준다 (JOB-11·API-056).
     */
    @Component
    public static class HttpRecording implements Recording {
        private final AiServerHttp aiServerHttp;

        public HttpRecording(AiServerHttp aiServerHttp) {
            this.aiServerHttp = aiServerHttp;
        }

        @Override
        public Recorded record(Call call, RecordRequest request) {
            Recorded recorded = aiServerHttp.post(EVAL_RECORDS_URI, call, request, Recorded.class);
            // 완료 상태에는 LangSmith 주소가 꼭 있어야 한다 (eval_runs_completed_url)
            if (recorded.url() == null || recorded.url().isBlank()) {
                throw new EvalAiException(AI_OUTPUT_INVALID, false, true, "기록 응답에 주소 없음");
            }
            return recorded;
        }
    }
}
