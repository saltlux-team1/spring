package com.nagalge.domain.handover.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nagalge.domain.account.dto.AccountDto.Invite;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.OffsetDateTime;
import java.util.*;

public class HandoverDto {
    public record Question(
            @Pattern(regexp = "[1-9][0-9]{0,18}") String sourceQuestionId,
            @NotBlank String sectionName,
            @NotBlank String text,
            @NotNull Boolean required) {}

    public record Writer(
            @Email @NotBlank @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "predecessor|active_predecessor") String role) {}

    public record Successor(@Email @NotBlank @Size(max = 254) String email) {}

    public record Create(
            @Positive Integer standardFormVersionNo,
            @NotNull List<@NotNull @Valid Question> questions,
            @NotNull @Valid Writer writer,
            @NotNull @Valid Successor successor) {}

    public record Summary(
            String id,
            String status,
            String myRole,
            OffsetDateTime openedAt,
            OffsetDateTime firstApprovedAt,
            OffsetDateTime closeDueAt) {}

    /** API-015 인수인계 건 목록 */
    public record Handovers(List<Summary> items) {}

    /** API-017 직접 작성으로 바꾸거나 API-018 종료를 선언한 건 */
    public record ChangedHandover(
            Summary handover,
            @JsonInclude(JsonInclude.Include.NON_NULL) String notice    // 이미 처리한 건이면 already_done, 아니면 null
    ) {}

    public record Created(Summary handover, List<Invite> invitations)
            implements com.nagalge.domain.account.service.Sessions.CaseResult {
        public String caseId() {
            return handover.id();
        }
    }

    public record Participant(
            String role,
            String email,
            String invitationId,
            String invitationStatus,
            boolean accessEnded) {}

    public record Declaration(
            boolean canDeclare,
            OffsetDateTime autoCloseAt,
            OffsetDateTime declaredAt,
            OffsetDateTime proposedCloseAt) {}

    public record Failure(String jobId, String code) {}

    public record Detail(
            Summary handover,
            Boolean isDirectWrite,
            String materialStatus,
            List<Participant> participants,
            List<Failure> failures,
            Declaration closeDeclaration) {}
}
