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
    private OffsetDateTime createdAt;

    @Embeddable
    public record Item(@Convert(converter = IdConverter.class) String questionId, int sectionNo, String sectionName, int questionNo,
                       String text, boolean required) {}

    @ElementCollection
    @CollectionTable(name = "form_questions", joinColumns = @JoinColumn(name = "form_version_id"))
    @OrderColumn(name = "position")
    private List<Item> items = new ArrayList<>();

    protected FormVersion() {}

    public FormVersion(String companyId, Form form) {
        this.companyId = companyId;
        versionNo = form.versionNo();
        createdAt = form.createdAt();
        for (var section : form.sections())
            for (var q : section.questions())
                items.add(new Item(q.id(), section.order(), section.name(), q.order(), q.text(), q.required()));
    }

    public Form view() {
        var sections = new ArrayList<Form.Section>();
        for (Item item : items) {
            if (sections.size() < item.sectionNo())
                sections.add(new Form.Section(item.sectionNo(), item.sectionName(), new ArrayList<>()));
            sections.getLast().questions().add(new Form.Question(item.questionId(), item.questionNo(),
                    item.text(), item.required()));
        }
        return new Form(versionNo, createdAt, sections);
    }
}
