package com.nagalge.domain.handover.entity;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.handover.dto.HandoverDto.*;

import java.time.OffsetDateTime;
import java.util.*;

public class Handover {
    public final String id;
    public final Member owner;
    public final OffsetDateTime opened;
    public final Create snapshot;
    public final Map<Member, String> access = new LinkedHashMap<>();
    public String status = "drafting", materialStatus = "collecting";
    public List<Failure> failures = List.of();
    public boolean direct;
    public OffsetDateTime approved, due, declared;

    public Handover(String id, Member owner, Create body, OffsetDateTime now) {
        this.id = id;
        this.owner = owner;
        this.opened = now;
        snapshot =
                new Create(
                        body.standardFormVersionNo(),
                        List.copyOf(body.questions()),
                        body.writer(),
                        body.successor());
        access.put(owner, "supervisor");
    }

    public boolean active(OffsetDateTime now) {
        return due == null || now.isBefore(due);
    }

    public String role(Member m) {
        if (m.ended() || !owner.company.equals(m.company)) return null;
        if (m == owner && !m.has("supervisor")) return null;
        return access.get(m);
    }

    public Summary summary(String role) {
        return new Summary(id, status, role, opened, approved, due);
    }

    public Declaration declaration(OffsetDateTime now) {
        if (approved == null) return null;
        return new Declaration(
                declared == null && !now.plusDays(7).isAfter(due),
                approved.plusMonths(1),
                declared,
                declared == null ? now.plusDays(7) : due);
    }
}
