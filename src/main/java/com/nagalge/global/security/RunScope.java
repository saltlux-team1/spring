package com.nagalge.global.security;

/**
 * AI 호출 한 번이 볼 수 있는 범위. RunScopes 가 서명해서 X-Run-Scope 로 보낸다.
 * runId: AI 실행 한 번의 번호. AI 서버가 보내는 conversationId 와 같아야 한다
 */
public record RunScope(
        String action,      // 허용할 작업
        String companyId,
        String handoverId,
        String documentId,
        String runId        // run-beta-{handoverId}-{traceId}
) {
    public static final String FIND_EVIDENCE = "find_evidence";
    public static final String FIND_APPROVED_EVIDENCE = "find_approved_evidence";
    public static final String DELETE_TRACES = "delete_traces";

    /** 작업, 회사, 건, 실행 번호가 모두 같아야 허용한다 */
    public boolean allows(String action, String companyId, String handoverId, String runId) {

        return this.action.equals(action)
                && this.companyId.equals(companyId)
                && this.handoverId.equals(handoverId)
                && this.runId.equals(runId);
    }
}
