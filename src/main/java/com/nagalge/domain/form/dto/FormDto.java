package com.nagalge.domain.form.dto;

import com.nagalge.domain.form.entity.Form;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;

public class FormDto {
    public record Input(
            @Positive Integer baseVersionNo,
            @NotNull List<@NotNull @Valid SectionInput> sections) {}

    public record SectionInput(
            @NotBlank String name, @NotNull List<@NotNull @Valid QuestionInput> questions) {}

    public record QuestionInput(@NotBlank String text, @NotNull Boolean required) {}

    public record Response(Form form) {}
}
