package com.nagalge.domain.form.entity;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;
import java.util.*;

@Entity
@Table(name = "form_versions")
public class FormVersion {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Convert(converter = IdConverter.class) private String companyId;
    private int versionNo;
    @Convert(converter = IdConverter.class) private String createdBy;
    private OffsetDateTime createdAt;

    @OneToMany(mappedBy = "formVersion", cascade = CascadeType.ALL)
    @OrderBy("sectionOrder, questionOrder")
    private List<FormQuestion> items = new ArrayList<>();

    protected FormVersion() {}

    public FormVersion(String companyId, String createdBy, int versionNo, OffsetDateTime createdAt) {
        this.companyId = companyId;
        this.createdBy = createdBy;
        this.versionNo = versionNo;
        this.createdAt = createdAt;
    }

    public void add(int sectionOrder, String sectionName, int questionOrder, String text, boolean required) {
        items.add(new FormQuestion(companyId, this, sectionOrder, sectionName, questionOrder, text, required));
    }

    public int versionNo() {
        return versionNo;
    }

    public Form view() {
        var sections = new ArrayList<Form.Section>();
        for (FormQuestion item : items) {
            if (sections.size() < item.sectionOrder()) {
                sections.add(new Form.Section(item.sectionOrder(), item.sectionName(), new ArrayList<>()));
            }
            sections.getLast().questions().add(new Form.Question(item.id(), item.questionOrder(),
                    item.text(), item.required()));
        }
        return new Form(versionNo, createdAt, sections);
    }
}
