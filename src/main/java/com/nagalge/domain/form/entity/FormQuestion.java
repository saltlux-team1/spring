package com.nagalge.domain.form.entity;

import jakarta.persistence.*;
import com.nagalge.global.config.IdConverter;

// 표준 양식 문항 (TBL-006). 문항 번호는 표의 id를 그대로 쓴다
@Entity
@Table(name = "form_questions")
public class FormQuestion {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    @ManyToOne(optional = false) private FormVersion formVersion;
    private int sectionOrder;
    private String sectionName;
    private int questionOrder;
    private String questionText;
    @Column(name = "is_required") private boolean required;

    protected FormQuestion() {}

    FormQuestion(String companyId, FormVersion formVersion, int sectionOrder, String sectionName,
                 int questionOrder, String questionText, boolean required) {
        this.companyId = companyId;
        this.formVersion = formVersion;
        this.sectionOrder = sectionOrder;
        this.sectionName = sectionName;
        this.questionOrder = questionOrder;
        this.questionText = questionText;
        this.required = required;
    }

    public String id() { return id.toString(); }
    public int sectionOrder() { return sectionOrder; }
    public String sectionName() { return sectionName; }
    public int questionOrder() { return questionOrder; }
    public String text() { return questionText; }
    public boolean required() { return required; }
}
