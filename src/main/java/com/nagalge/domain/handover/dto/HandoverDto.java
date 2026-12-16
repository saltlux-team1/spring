package com.nagalge.domain.handover.dto;

import com.nagalge.domain.account.dto.AccountDto.Invite;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;
import java.util.*;

public class HandoverDto {
    @jakarta.persistence.Embeddable
    public record Question(
            @Convert(converter = IdConverter.class) @Pattern(regexp = "[1-9][0-9]{0,18}") String sourceQuestionId,
            @NotBlank String sectionName,
            @NotBlank String text,
            @NotNull Boolean required) {}

    public record Writer(
            @Email @NotBlank @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "predecessor|current_predecessor") String role) {}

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

    @jakarta.persistence.Embeddable
    public record Failure(String jobId, String code) {}

    public record Detail(
            Summary handover,
            Boolean isDirectWrite,
            String materialStatus,
            List<Participant> participants,
            List<Failure> failures,
            Declaration closeDeclaration) {}
}
