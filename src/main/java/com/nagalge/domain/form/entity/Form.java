package com.nagalge.domain.form.entity;

import java.time.OffsetDateTime;
import java.util.List;

public record Form(int versionNo, OffsetDateTime createdAt, List<Section> sections) {
    public record Section(int order, String name, List<Question> questions) {}

    public record Question(String id, int order, String text, boolean required) {}
}
