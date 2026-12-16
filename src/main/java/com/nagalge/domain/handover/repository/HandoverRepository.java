package com.nagalge.domain.handover.repository;

import com.nagalge.domain.handover.entity.Handover;

import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
public class HandoverRepository {
    private final Map<String, Handover> cases = new LinkedHashMap<>();
    private long sequence;

    public String next() {
        return Long.toString(++sequence);
    }

    public void add(Handover h) {
        cases.put(h.id, h);
    }

    public Handover find(String id) {
        return cases.get(id);
    }

    public List<Handover> all() {
        return List.copyOf(cases.values());
    }

    public void remove(String id) {
        cases.remove(id);
    }
}
