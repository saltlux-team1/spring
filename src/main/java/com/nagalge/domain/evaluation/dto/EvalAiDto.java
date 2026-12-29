package com.nagalge.domain.evaluation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * JOB-10 이 AI 서버에 보내고 받는 값.
 * 요청과 응답은 ai 저장소 계약 그대로다. IAPI-007 의 retrievedEvidence 만 베타봇 쪽에 추가를 요청한 필드다.
 */
public class EvalAiDto {

    /** 회사·건 범위 (평가 전용 회사·건) */
    public record Scope(
            String companyId,
            String handoverId
    ) {}

    /** 호출 한 번의 머리글 값. runScope 는 X-Run-Scope, traceId 는 X-Trace-Id 로 보낸다 */
    public record Call(
            Scope scope,
            String runScope,
            String traceId
    ) {}

    /**
     * 근거 조각 위치. DB(evidence_spans·evidence)와 같은 snake_case 이름을 쓴다.
     * 승인본 항목처럼 위치가 없는 검색 근거는 순위를 지키려고 세 값이 모두 null 이다. 정답 구간은 null 이 없다
     */
    public record Span(
            @JsonProperty("doc_id") String docId,
            @JsonProperty("start_char") Integer startChar,
            @JsonProperty("end_char") Integer endChar
    ) {
        private static final Span UNKNOWN = new Span(null, null, null);

        /** 값이 하나라도 없으면 위치를 모르는 것으로 본다 */
        public static Span of(String docId, Integer startChar, Integer endChar) {
            boolean located = docId != null && startChar != null && endChar != null;

            return located ? new Span(docId, startChar, endChar) : UNKNOWN;
        }
    }

    /** 외부 모델 호출 한 번의 기록 → ai_calls (TBL-030) */
    public record AiCall(
            String callRef,
            String purpose,
            String model,
            String promptVersion,
            String reasoningSetting,
            OffsetDateTime sentAt,
            int inputTokens,
            int outputTokens,
            int cacheReadTokens,
            int cacheWriteTokens,
            BigDecimal costUsd,
            Integer firstTokenMs,
            Integer totalMs,
            String result,
            String stopReason,
            String traceId
    ) {}

    // ── IAPI-007 베타봇 답 (+ IAPI-012 근거 검색) ─────────────────────────

    /** JOB-10 이 문항마다 묻는 값. searchMode: graph / vector */
    public record AnswerRequest(
            Scope scope,
            String question,
            String searchMode
    ) {}

    /** evidence: 검색한 조각 위치를 순위순으로 */
    public record Answer(
            String answer,
            List<Span> evidence,
            List<AiCall> aiCalls
    ) {}

    /** AI 서버로 보내는 본문. 계약에 없는 필드가 있으면 AI 서버가 거절한다 */
    public record CreateBetaAnswer(
            Scope scope,
            String question,
            List<String> history        // 평가에는 앞 대화가 없어 항상 빈 목록
    ) {}

    /** AI 서버가 돌려주는 본문 중 평가에 쓰는 값 */
    public record CreatedBetaAnswer(
            String verdict,             // answered, unknown, out_of_scope
            String answer,              // 모름이나 업무 밖이면 null
            List<RetrievedEvidence> retrievedEvidence,  // 순위순. AI 서버가 아직 이 필드를 주지 않으면 null
            List<AiCall> aiCalls
    ) {}

    /** 답을 만드는 모델에 넘긴 근거 하나. 승인본 항목이면 모두 null */
    public record RetrievedEvidence(
            String docId,
            Integer startChar,
            Integer endChar
    ) {}

    // ── IAPI-009 평가 채점 ───────────────────────────────────────────────

    public record GradeRequest(
            Scope scope,
            String runId,
            String resultId,
            String question,
            String expectedAnswer,
            List<String> requiredFacts,
            List<String> optionalFacts,
            String answer
    ) {}

    /** kind: required / optional, verdict: correct / missing / wrong */
    public record FactJudgement(
            String kind,
            String fact,
            String verdict
    ) {}

    public record Grade(
            List<FactJudgement> factJudgements,
            int score,
            List<AiCall> aiCalls
    ) {}

    // ── IAPI-010 LangSmith 평가 기록 ─────────────────────────────────────

    /** 검색 방식 하나의 집계. 지표는 정답 구간이 있는 문항만으로 낸다 */
    public record ModeSummary(
            String searchMode,
            Double accuracy,
            Double recallAt5,
            Double precisionAt5,
            Double mrr,
            int gradedCount,
            int errorCount,
            BigDecimal costUsd
    ) {}

    /** 결과 행 하나 */
    public record RecordItem(
            String resultId,
            String searchMode,
            String question,
            String expectedAnswer,
            String answer,
            String result,
            Integer score,
            List<FactJudgement> factJudgements,
            List<Span> evidenceSpans,
            List<Span> evidence
    ) {}

    /** recordId: 실행 행에 처음 저장한 외부 기록 UUID. 다시 보내도 같은 기록이 되게 쓴다 */
    public record RecordRequest(
            Scope scope,
            String runId,
            UUID recordId,
            String purpose,
            String searchMode,
            OffsetDateTime startedAt,
            List<ModeSummary> modes,
            List<RecordItem> items
    ) {}

    public record Recorded(String url) {}
}
