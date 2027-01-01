package com.nagalge.domain.inquiry.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

/** 후임자 문의 (TBL-022) */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "inquiries")
public class Inquiry {
    public static final String WAITING = "waiting";
    public static final String ANSWERED = "answered";   // 답을 그래프에 반영한 뒤에만 이 상태가 된다

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long handoverId;
    private Long messageId;                             // 문의를 보낸 베타봇 답
    private Long senderId;
    private String content;
    private String status;
    private String answer;
    private OffsetDateTime sentAt;
    private OffsetDateTime answeredAt;

    public boolean isAnswered() {

        return ANSWERED.equals(status);
    }
}
