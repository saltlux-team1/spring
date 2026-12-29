package com.nagalge.domain.document.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** 승인 요청본(approval_requests.content)의 모양. API-033이 저장하고, 승인할 때 지식 그래프에 넣으려고 읽는다 */
public record ApprovalContent(
        List<Section> sections,
        List<Object> qaPairs            // 명세에 형식이 없어 지금은 항상 빈 목록
) {

    // 양식의 섹션 하나
    public record Section(String name, List<Item> items) {}

    // 문항 하나의 답
    public record Item(
            String questionId,
            String text,                // 문항 문구
            Boolean required,           // 필수 문항인지
            String content,             // 승인받을 답. 비워 둔 선택 문항이면 ""
            String sourceType,          // 내용을 누가 썼는지. 빈 항목이면 null
            String materialValue,       // '자료와 다름'일 때 자료 쪽 값. 아니면 null
            List<Source> sources
    ) {}

    // 답의 근거가 된 자료 조각
    public record Source(
            String chunkId,             // chunks.id. 베타봇이 이 번호로 본문을 찾는다
            String target,              // content: 내용의 근거, 그 밖: 자료 쪽 값의 근거
            String fileName,
            String location,
            OffsetDateTime fileDatedAt
    ) {}
}
