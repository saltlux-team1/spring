package com.nagalge.domain.handover.entity;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.handover.dto.HandoverDto.*;

import java.time.OffsetDateTime;
import java.util.*;

import jakarta.persistence.*;

@Entity
@Table(name = "handovers")
public class Handover {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Version private Long version;

    protected Handover() {}

    public String id() {
        return id.toString();
    }

    @ManyToOne public Member owner;
    public OffsetDateTime opened;
    private Integer standardFormVersionNo;
    private String writerEmail, writerRole, successorEmail;

    @ElementCollection
    @CollectionTable(name = "handover_questions", joinColumns = @JoinColumn(name = "handover_id"))
    @OrderColumn(name = "position")
    private List<Question> questions = new ArrayList<>();

    @ElementCollection
    @CollectionTable(name = "handover_access", joinColumns = @JoinColumn(name = "handover_id"))
    @MapKeyJoinColumn(name = "member_id")
    @Column(name = "role")
    public Map<Member, String> access = new LinkedHashMap<>();
    public String status = "drafting", materialStatus = "collecting";

    @ElementCollection
    @CollectionTable(name = "handover_failures", joinColumns = @JoinColumn(name = "handover_id"))
    public List<Failure> failures = new ArrayList<>();
    public boolean direct;
    public OffsetDateTime approved, due, declared;

    public Handover(Member owner, Create body, OffsetDateTime now) {
        this.owner = owner;
        opened = now;
        standardFormVersionNo = body.standardFormVersionNo();
        writerEmail = body.writer().email();
        writerRole = body.writer().role();
        successorEmail = body.successor().email();
        questions.addAll(body.questions());
        access.put(owner, "supervisor");
    }

    public Create snapshot() {
        return new Create(standardFormVersionNo, List.copyOf(questions),
                new Writer(writerEmail, writerRole), new Successor(successorEmail));
    }

    public boolean active(OffsetDateTime now) {
        return due == null || now.isBefore(due);
    }

    public String role(Member m) {
        if (m.ended() || m.company == null || !owner.company.id().equals(m.company.id())) return null;
        if (m.equals(owner) && !m.has("supervisor")) return null;
        return access.get(m);
    }

    public Summary summary(String role) {
        return new Summary(id(), status, role, opened, approved, due);
    }

    public Declaration declaration(OffsetDateTime now) {
        if (approved == null) return null;
        return new Declaration(
                declared == null && !now.plusDays(7).isAfter(due),
                approved.withOffsetSameInstant(java.time.ZoneOffset.ofHours(9)).plusMonths(1),
                declared,
                declared == null ? now.plusDays(7) : due);
    }
}
