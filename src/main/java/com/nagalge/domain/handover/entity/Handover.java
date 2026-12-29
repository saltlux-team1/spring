package com.nagalge.domain.handover.entity;

import com.nagalge.domain.account.entity.Invitation;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.form.entity.FormVersion;
import com.nagalge.domain.handover.dto.HandoverDto.*;

import java.time.OffsetDateTime;
import java.util.*;

import jakarta.persistence.*;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@DynamicUpdate
@Table(name = "handovers")
public class Handover {
    // 건의 상태 (status)
    public static final String DRAFTING = "drafting";
    public static final String APPROVAL_PENDING = "approval_pending";
    public static final String APPROVED = "approved";
    public static final String CLOSED = "closed";    // 종료가 확정돼 삭제를 기다린다 (JOB-09)
    // 자료의 상태 (material_status)
    public static final String MATERIAL_COLLECTING = "collecting";
    public static final String MATERIAL_PROCESSING = "processing";
    public static final String MATERIAL_COMPLETED = "completed";
    public static final String MATERIAL_FAILED = "failed";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    protected Handover() {}

    public String id() {
        return id.toString();
    }

    @ManyToOne(optional = false) public Member.Company company;
    @ManyToOne private FormVersion formVersion;
    private UUID requestKey;
    @Column(name = "opened_at") public OffsetDateTime opened;

    @OneToMany(mappedBy = "handover", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("sectionOrder, questionOrder")
    private List<HandoverQuestion> questions = new ArrayList<>();

    @OneToMany(mappedBy = "handover", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("id")
    public List<HandoverAccess> access = new ArrayList<>();

    // 작성자·후임자 이메일과 작성자 역할은 이 건의 초대에 있다 (읽기 전용)
    @OneToMany
    @JoinColumn(name = "handover_id", insertable = false, updatable = false)
    @OrderBy("id")
    private List<Invitation> invitations = new ArrayList<>();

    public String status = DRAFTING;
    public String materialStatus = MATERIAL_COLLECTING;
    @Column(name = "direct_write_at") private OffsetDateTime directWriteAt;
    @Column(name = "first_approved_at") public OffsetDateTime approved;
    @Column(name = "close_due_at") public OffsetDateTime due;
    @Column(name = "close_declared_at") public OffsetDateTime declared;
    // 평가 전용 건. 평가를 시작할 때 SQL로 만들고 바꿀 수 없다 (handovers_guard)
    @Column(name = "is_evaluation", insertable = false, updatable = false) private boolean evaluation;

    public Handover(Member owner, FormVersion formVersion, UUID requestKey, Create body, OffsetDateTime now) {
        this.company = owner.company;
        this.formVersion = formVersion;
        this.requestKey = requestKey;
        opened = now;
        // 섹션 순서는 섹션 이름이 처음 나온 순서, 문항 순서는 섹션 안에서 매긴다
        var sections = new LinkedHashMap<String, Integer>();
        var counts = new HashMap<String, Integer>();
        for (Question question : body.questions()) {
            int section = sections.computeIfAbsent(question.sectionName(), name -> sections.size() + 1);
            int order = counts.merge(question.sectionName(), 1, Integer::sum);
            questions.add(new HandoverQuestion(this, section, order, question));
        }
        access.add(new HandoverAccess(this, owner, Member.SUPERVISOR, null));
    }

    public Member owner() {
        return access.stream()
                .filter(memberAccess -> memberAccess.role.equals(Member.SUPERVISOR))
                .map(memberAccess -> memberAccess.member)
                .findFirst()
                .orElseThrow();
    }

    private Invitation invitation(boolean successor) {
        return invitations.stream()
                .filter(invitation -> invitation.role.equals(HandoverAccess.SUCCESSOR) == successor)
                .findFirst()
                .orElse(null);
    }

    public Create snapshot() {
        Invitation writer = invitation(false);
        Invitation successor = invitation(true);
        return new Create(
                formVersion == null ? null : formVersion.versionNo(),
                questions.stream().map(HandoverQuestion::view).toList(),
                writer == null ? null : new Writer(writer.email, writer.role),
                successor == null ? null : new Successor(successor.email));
    }

    // 초대를 지우기 전에 읽기 전용 목록에서도 뺀다
    public void forgetInvitations() {
        invitations.clear();
    }

    public boolean isDirect() {
        return directWriteAt != null;
    }

    public void writeDirectly(OffsetDateTime now) {
        directWriteAt = now;
    }

    public boolean isActive(OffsetDateTime now) {
        return !isClosed() && (due == null || now.isBefore(due));
    }

    // 종료가 확정돼 삭제를 기다리는 건 (JOB-09)
    public boolean isClosed() {
        return status.equals(CLOSED);
    }

    // 행은 삭제 작업이 끝날 때까지 남는다. 같은 생성 요청 키를 다시 쓸 수 있게 키를 비켜 준다
    public void close() {
        status = CLOSED;
        requestKey = UUID.randomUUID();
    }

    // 끝나지 않은 접근 권한
    public List<HandoverAccess> current() {
        return access.stream().filter(HandoverAccess::isActive).toList();
    }

    public String role(Member member) {
        if (member.isEnded() || member.company == null || !company.id().equals(member.company.id())) return null;
        if (member.equals(owner()) && !member.has(Member.SUPERVISOR)) return null;
        return current().stream()
                .filter(memberAccess -> memberAccess.member.equals(member))
                .map(memberAccess -> memberAccess.role)
                .findFirst()
                .orElse(null);
    }

    public Summary summary(String role) {
        return new Summary(id(), status, role, opened, approved, due);
    }

    public boolean isEvaluation() {
        return evaluation;
    }

    // 승인 전이거나, 종료일이 없는 평가 전용 건이면 null
    public Declaration declaration(OffsetDateTime now) {
        if (approved == null || evaluation) return null;
        return new Declaration(
                declared == null && !now.plusDays(7).isAfter(due),
                approved.withOffsetSameInstant(java.time.ZoneOffset.ofHours(9)).plusMonths(1),
                declared,
                declared == null ? now.plusDays(7) : due);
    }
}
