package com.nagalge.domain.inquiry.dto;

import jakarta.validation.constraints.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 베타봇 화면의 요청과 응답 (API-044, API-045). 화면(React)  ←── BetabotDto ──→  Spring */
public class BetabotDto {

    /** API-045 묻기 요청 */
    public record Ask(
            @NotNull UUID clientQuestionId,     // 화면이 질문마다 만드는 ID. 다시 보낼 때도 같은 값을 쓴다
            @NotBlank String question
    ) {}

    /** API-045 묻기 응답 */
    public record Answer(Message message) {}

    /** API-044 대화 보기 응답. 오래된 순이고, 대화가 없으면 빈 목록이다 */
    public record Messages(List<Message> items) {}

    /** 질문 하나와 그 답 */
    public record Message(
            String id,
            String question,
            String result,                      // answered, unknown, out_of_scope
            String answer,                      // 모름이나 업무 밖이면 null
            List<Evidence> evidences,
            List<Conflict> conflicts,
            OffsetDateTime askedAt,
            String inquiryId                    // 이 답에서 보낸 문의. 없으면 null
    ) {}

    /** 예: 자료 조각 "단가표.xlsx > 2행", 승인본 항목 "승인본 > 정산 주기" */
    public record Evidence(
            int no,
            String kind,
            String label
    ) {}

    /** 근거끼리 값이 다를 때, 답에 쓰지 않은 다른 값 */
    public record Conflict(
            String value,
            List<Evidence> evidences
    ) {}
}
