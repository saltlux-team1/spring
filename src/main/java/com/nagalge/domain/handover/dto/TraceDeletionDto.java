package com.nagalge.domain.handover.dto;

/** AI 서버의 LangSmith 기록 삭제 (IAPI-011) 요청과 응답. Spring  ←── TraceDeletionDto ──→  AI 서버 */
public class TraceDeletionDto {

    /** 삭제 요청 */
    public record DeleteTraces(Scope scope) {}

    /** 기록을 지울 회사와 건 */
    public record Scope(
            String companyId,
            String handoverId
    ) {}

    /** 삭제 응답. deletedCount는 LangSmith가 접수한 기록 수이고, 없으면 잘못된 응답이다 */
    public record DeletedTraces(Integer deletedCount) {}
}
