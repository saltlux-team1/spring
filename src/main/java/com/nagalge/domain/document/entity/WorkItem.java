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
}
