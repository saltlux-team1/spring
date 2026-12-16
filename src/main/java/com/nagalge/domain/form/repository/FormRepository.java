package com.nagalge.domain.form.repository;

import com.nagalge.domain.form.entity.Form;

import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
public class FormRepository {
    private final Map<String, List<Form>> forms = new HashMap<>();
    private long sequence;

    public String next() {
        return Long.toString(++sequence);
    }

    public Form get(String company, Integer version) {
        var history = forms.get(company);
        if (history == null) return null;
        if (version == null) return history.getLast();
        return version > 0 && version <= history.size() ? history.get(version - 1) : null;
    }

    public void add(String company, Form form) {
        forms.computeIfAbsent(company, k -> new ArrayList<>()).add(form);
    }
}
