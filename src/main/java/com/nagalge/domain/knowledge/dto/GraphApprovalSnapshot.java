package com.nagalge.domain.knowledge.dto;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 승인본 저장에 쓰는 항목과 출처의 스냅샷이다. */
public record GraphApprovalSnapshot(List<Item> items) {

    public GraphApprovalSnapshot {
        items = List.copyOf(items).stream().sorted(Comparator.comparing(Item::questionId)).toList();
        if (items.stream().map(Item::questionId).distinct().count() != items.size()) {
            throw new IllegalArgumentException("An approval snapshot can contain only one item per question");
        }
    }

    public record Item(
            String questionId,
            String title,
            String value,
            String materialValue, // 비교 자료가 없는 항목은 null
            List<Citation> citations
    ) {
        public Item {
            requireText(questionId, "questionId");
            requireText(title, "title");
            requireText(value, "value");
            citations = List.copyOf(citations).stream().distinct()
                    .sorted(Comparator.comparing(Citation::target).thenComparing(Citation::kind)
                            .thenComparing(Citation::sourceId))
                    .toList();
            if (citations.stream().noneMatch(citation -> citation.target() == Target.CONTENT)) {
                throw new IllegalArgumentException("An approved answer must have a source");
            }
            if (citations.stream().anyMatch(citation -> citation.target() == Target.MATERIAL_VALUE)) {
                requireText(materialValue, "materialValue");
            }
        }
    }

    public record Citation(
            Target target,
            Kind kind,
            String sourceId,
            String fileName, // 작성자 근거는 파일 이름이 없어 null
            String location, // 작성자 근거는 파일 위치가 없어 null
            String date // 자료에 결정 날짜가 없으면 null
    ) {
        public Citation {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(kind, "kind");
            requireText(sourceId, "sourceId");
            if (target == Target.MATERIAL_VALUE && kind != Kind.MATERIAL) {
                throw new IllegalArgumentException("A material comparison must refer to a material source");
            }
            if (date != null) {
                date = LocalDate.parse(date).toString();
            }
        }
    }

    public enum Target { CONTENT, MATERIAL_VALUE }

    public enum Kind { MATERIAL, AUTHOR }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
