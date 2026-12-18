package com.nagalge.domain.handover.entity;

import com.nagalge.domain.handover.dto.HandoverDto.Question;
import com.nagalge.global.config.IdConverter;

import jakarta.persistence.*;

// 건을 만들 때 복사한 양식 문항 (TBL-008)
@Entity
@Table(name = "handover_questions")
public class HandoverQuestion {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @ManyToOne(optional = false) private Handover handover;
    @Convert(converter = IdConverter.class) private String sourceQuestionId;
    private int sectionOrder;
    private String sectionName;
    private int questionOrder;
    private String questionText;
    @Column(name = "is_required") private boolean required;

    protected HandoverQuestion() {}

    HandoverQuestion(Handover handover, int sectionOrder, int questionOrder, Question q) {
        this.companyId = handover.company.id();
        this.handover = handover;
        this.sourceQuestionId = q.sourceQuestionId();
        this.sectionOrder = sectionOrder;
        this.sectionName = q.sectionName();
        this.questionOrder = questionOrder;
        this.questionText = q.text();
        this.required = q.required();
    }

    Question view() {
        return new Question(sourceQuestionId, sectionName, questionText, required);
    }
}
