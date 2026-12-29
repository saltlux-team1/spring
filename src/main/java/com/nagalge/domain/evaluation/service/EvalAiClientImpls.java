package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.*;
import com.nagalge.domain.evaluation.entity.EvalResult;
import com.nagalge.domain.evaluation.service.EvalAiClients.*;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository;
import com.nagalge.global.security.RunScopes;
import org.springframework.stereotype.Component;

import java.util.List;

/** JOB-10·JOB-11 이 쓰는 AI 서버 API 구현 */
public final class EvalAiClientImpls {
    private static final String BETA_ANSWERS_URI = "/internal/v1/beta-answers";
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

    /** IAPI-007 POST /internal/v1/beta-answers. 평가 전용 건의 최신 승인본으로 답하게 한다 */
    @Component
    public static class HttpBetabotAnswers implements BetabotAnswers {
        // AI 서버가 만드는 conversationId 와 같은 형식이어야 근거 찾기(IAPI-012)가 거절하지 않는다
        private static final String RUN_ID_PREFIX = "run-beta-";
        // 모름과 업무 밖은 답이 null 로 온다. 답하지 않은 것도 채점하도록 글로 바꾼다
        private static final String UNKNOWN_ANSWER = "문서에서 답을 찾을 수 없습니다.";
        private static final String OUT_OF_SCOPE_ANSWER = "업무와 관련 없는 질문이라 답하지 않았습니다.";

        private final AiServerHttp aiServerHttp;
        private final RunScopes runScopes;
        private final BetabotMessageRepository betabotMessageRepository;

        public HttpBetabotAnswers(
                AiServerHttp aiServerHttp,
                RunScopes runScopes,
                BetabotMessageRepository betabotMessageRepository
        ) {
            this.aiServerHttp = aiServerHttp;
            this.runScopes = runScopes;
            this.betabotMessageRepository = betabotMessageRepository;
        }

        @Override
        public Answer answer(Call call, AnswerRequest request) {
            // AI 서버는 검색 방식을 받지 않는다. 그냥 부르면 graph 결과가 vector 로 저장된다
            if (!EvalResult.GRAPH.equals(request.searchMode())) {
                throw EvalAiException.notConnected("IAPI-007 " + request.searchMode() + " 검색");
            }

            Call signedCall = new Call(call.scope(), issueRunScope(call), call.traceId());
            var body = new CreateBetaAnswer(request.scope(), request.question(), List.of());
            CreatedBetaAnswer created = aiServerHttp.post(
                    BETA_ANSWERS_URI, signedCall, body, CreatedBetaAnswer.class);

            return new Answer(toAnswerText(created), toSpans(created.retrievedEvidence()), created.aiCalls());
        }

        // 토큰이 60초 뒤 만료되므로 부를 때마다 새로 만든다
        private String issueRunScope(Call call) {
            Scope scope = call.scope();
            Long documentId = betabotMessageRepository
                    .findLatestDocumentId(Long.valueOf(scope.companyId()), Long.valueOf(scope.handoverId()))
                    .orElseThrow(() -> EvalAiException.notConnected("IAPI-007 평가 전용 건 승인본"));
            String runId = RUN_ID_PREFIX + scope.handoverId() + "-" + call.traceId();

            return runScopes.forApprovedEvidence(
                    scope.companyId(), scope.handoverId(), documentId.toString(), runId);
        }

        private String toAnswerText(CreatedBetaAnswer created) {
            return switch (created.verdict()) {
                case BetabotMessage.ANSWERED -> created.answer();
                case BetabotMessage.UNKNOWN -> UNKNOWN_ANSWER;
                case BetabotMessage.OUT_OF_SCOPE -> OUT_OF_SCOPE_ANSWER;
                case null, default -> throw new EvalAiException(AI_OUTPUT_INVALID, false, true, "베타봇 판정 형식");
            };
        }

        private List<Span> toSpans(List<RetrievedEvidence> retrievedEvidence) {
            // 빈 목록으로 넘기면 검색 지표가 0점으로 잘못 기록된다. 문항을 바꿔도 같으므로 실행을 멈춘다
            if (retrievedEvidence == null) {
                throw new EvalAiException(AI_OUTPUT_INVALID, true, false, "베타봇 응답에 retrievedEvidence 없음");
            }

            return retrievedEvidence.stream()
                    .map(found -> Span.of(found.docId(), found.startChar(), found.endChar()))
                    .toList();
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
