package com.nagalge.domain.document.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

@Entity
@Table(name = "work_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WorkItem {
    // source_type 값. 빈 항목이면 null
    public static final String MATERIAL = "material";    // 자료에서 채운 글
    public static final String MEMBER = "member";        // 사람이 쓴 글

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long companyId;
    private Long handoverId;      // 복합 FK라 연관관계 대신 id 칸으로
    private Long questionId;      // handover_questions.id

    private String draftContent;  // 알파봇이 처음 쓴 초안 (안 바뀜)
    private String content;       // 지금 내용
    private String sourceType;    // 빈 항목이면 null
    private String materialValue; // '자료와 다름'의 자료 쪽 값

    @Version
    private int lockVersion;      // 저장할 때마다 JPA가 +1

    private Long updatedBy;       // 알파봇이 쓴 그대로면 null
    private OffsetDateTime updatedAt;

    /** 사람이 쓴 글로 바꾼다. 빈 글이면 출처 종류와 자료 쪽 값도 비운다. */
    public void edit(String newContent, Long memberId, OffsetDateTime now) {
        if (newContent.isBlank()) {
            content = "";
            sourceType = null;
            materialValue = null;
        } else {
            // 자료로 채운 글을 처음 고치면, 고치기 전 글을 자료 쪽 값으로 남긴다
            if (MATERIAL.equals(sourceType)) materialValue = content;
            // 자료 쪽 값과 같은 글로 되돌리면 '자료와 다름'이 아니다
            if (newContent.equals(materialValue)) materialValue = null;
            content = newContent;
            sourceType = MEMBER;
        }
        updatedBy = memberId;
        updatedAt = now;
    }
}
