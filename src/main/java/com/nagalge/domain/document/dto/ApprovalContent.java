package com.nagalge.domain.document.dto;

import java.time.OffsetDateTime;
import java.util.List;

// 승인 요청본(approval_requests.content)에서 지식 그래프에 넣을 때 읽는 필드
public record ApprovalContent(List<Section> sections) {

    // 양식의 섹션 하나
    public record Section(String name, List<Item> items) {}

    // 문항 하나의 답
    public record Item(
            String questionId,
            String text,                // 문항 문구
            String content,             // 승인받을 답. 비워 둔 선택 문항이면 ""
            String materialValue,       // '자료와 다름'일 때 자료 쪽 값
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
