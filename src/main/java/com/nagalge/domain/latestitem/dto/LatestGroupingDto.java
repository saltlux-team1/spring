package com.nagalge.domain.latestitem.dto;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** IAPI-003 최신본 그룹 나누기로 AI 서버와 주고받는 값. AI 서버의 app/schemas/latest_grouping.py와 필드가 같아야 한다 */
public class LatestGroupingDto {

    public record GroupValues(
            Scope scope,
            List<Value> values
    ) {}

    public record Scope(
            String companyId,
            String handoverId
    ) {}

    public record Value(
            String valueId,
            String item,
            String value,
            LocalDate decidedOn,            // 날짜를 확인할 수 없으면 null
            Map<String, Object> metadata    // 거래처처럼 같은 항목인지 가르는 정보
    ) {}

    public record GroupedValues(
            List<Group> groups,
            List<AiCall> aiCalls
    ) {}

    public record Group(
            String label,
            String subject,                 // 거래처 같은 대상. 없으면 빈 글자
            List<String> valueIds
    ) {}
}
