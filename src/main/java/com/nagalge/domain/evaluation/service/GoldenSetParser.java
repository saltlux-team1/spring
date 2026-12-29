package com.nagalge.domain.evaluation.service;

import static com.nagalge.global.exception.ErrorCode.GOLDEN_SET_INVALID;
import static com.nagalge.global.exception.ErrorCode.VALIDATION_FAILED;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.Edit;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.Row;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import com.nagalge.global.response.RowErrorDetail;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * API-051 로 올린 골든셋 파일을 읽고 검증한다.
 *
 * 파일은 문항 객체의 JSON 배열이다. 하나라도 틀리면 아무것도 돌려주지 않고
 * GOLDEN_SET_INVALID 를 던진다. errors·rowErrors 의 문항 번호는 1부터 센다.
 * API-053 의 문항 하나도 같은 규칙으로 검증한다.
 */
@Component
public class GoldenSetParser {
    // 골든셋은 개발용 100 + 시험용 300 (DEC-032)
    public static final Map<String, Integer> REQUIRED_COUNTS =
            Map.of(GoldenQuestion.DEV, 100, GoldenQuestion.TEST, 300);

    // 입력 오류 이유 코드
    private static final String REQUIRED = "required";
    private static final String INVALID_FORMAT = "invalid_format";
    private static final String OUT_OF_RANGE = "out_of_range";
    private static final String COUNT_MISMATCH = "count_mismatch";
    private static final String DUPLICATE_QUESTION = "DUPLICATE_QUESTION";

    private final ObjectMapper objectMapper;

    public GoldenSetParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** API-051 파일을 검증해 문항 목록으로 바꾼다. 틀린 곳이 있으면 모두 모아 GOLDEN_SET_INVALID 하나로 던진다 */
    public List<Row> parse(byte[] file) {
        JsonNode root = readRoot(file);
        var check = new FileCheck(new ArrayList<>(), new ArrayList<>(), new HashMap<>(), new HashSet<>());
        List<Row> rows = new ArrayList<>();

        for (int i = 0; i < root.size(); i++) {
            Row row = readRow(root.get(i), i + 1, check);
            if (row != null) rows.add(row);
        }
        checkCounts(check);

        if (!check.errors().isEmpty() || !check.rowErrors().isEmpty()) {
            throw invalid(check.errors(), check.rowErrors());
        }

        return rows;
    }

    /** 파일을 읽으며 모으는 값. counts: 용도별 문항 수, questions: 지금까지 나온 질문 */
    private record FileCheck(
            List<FieldErrorDetail> errors,
            List<RowErrorDetail> rowErrors,
            Map<String, Integer> counts,
            Set<String> questions
    ) {}

    private JsonNode readRoot(byte[] file) {
        JsonNode root;
        try {
            root = objectMapper.readTree(file);
        } catch (JacksonException e) {
            throw invalid(List.of(new FieldErrorDetail("file", INVALID_FORMAT)), List.of());
        }
        if (root == null || !root.isArray()) {
            throw invalid(List.of(new FieldErrorDetail("file", INVALID_FORMAT)), List.of());
        }

        return root;
    }

    // 틀린 칸이 있으면 check에 적고 null
    private Row readRow(JsonNode item, int rowNumber, FileCheck check) {
        String rowPath = "rows[" + rowNumber + "]";
        if (!item.isObject()) {
            check.errors().add(new FieldErrorDetail(rowPath, INVALID_FORMAT));
            return null;
        }

        int errorsBefore = check.errors().size();
        String purpose = readPurpose(item, rowPath + ".", check.errors());
        Content content = readContent(item, rowPath + ".", check.errors());

        if (purpose != null) check.counts().merge(purpose, 1, Integer::sum);
        // 용도가 달라도 같은 질문은 둘 수 없다. 나중에 나온 문항을 표시한다
        if (content.question() != null && !check.questions().add(content.question())) {
            check.rowErrors().add(new RowErrorDetail(rowNumber, DUPLICATE_QUESTION));
        }
        if (check.errors().size() > errorsBefore) return null;

        return new Row(
                purpose,
                content.question(),
                content.expectedAnswer(),
                objectMapper.writeValueAsString(content.requiredFacts()),
                objectMapper.writeValueAsString(content.optionalFacts()),
                objectMapper.writeValueAsString(content.spans()));
    }

    private String readPurpose(JsonNode item, String path, List<FieldErrorDetail> errors) {
        String purpose = readText(item, "purpose", path, errors);
        if (purpose == null || REQUIRED_COUNTS.containsKey(purpose)) return purpose;

        errors.add(new FieldErrorDetail(path + "purpose", INVALID_FORMAT));
        return null;
    }

    private void checkCounts(FileCheck check) {
        REQUIRED_COUNTS.forEach((purpose, required) -> {
            if (!required.equals(check.counts().getOrDefault(purpose, 0))) {
                check.errors().add(new FieldErrorDetail(purpose + "Count", COUNT_MISMATCH));
            }
        });
    }

    /** API-053 본문을 검증한다. 틀리면 VALIDATION_FAILED. 용도는 바꿀 수 없으므로 읽지 않는다 */
    public Edit parseEdit(JsonNode body) {
        if (body == null || !body.isObject()) throw new BusinessException(VALIDATION_FAILED);

        List<FieldErrorDetail> errors = new ArrayList<>();
        Content content = readContent(body, "", errors);
        // 파일(API-051)과 달리 부가 사실도 꼭 보내야 한다. 빠뜨린 요청이 기존 부가 사실을 지우지 않게 한다
        if (!body.hasNonNull("optionalFacts")) errors.add(new FieldErrorDetail("optionalFacts", REQUIRED));
        OffsetDateTime baseUpdatedAt = readDateTime(body, "baseUpdatedAt", errors);
        if (!errors.isEmpty()) throw new BusinessException(VALIDATION_FAILED, errors);

        return new Edit(
                content.question(),
                content.expectedAnswer(),
                objectMapper.writeValueAsString(content.requiredFacts()),
                objectMapper.writeValueAsString(content.optionalFacts()),
                objectMapper.writeValueAsString(content.spans()),
                baseUpdatedAt);
    }

    /** 용도를 뺀 문항 내용. 틀린 칸은 errors 에 적는다 */
    private record Content(
            String question,
            String expectedAnswer,
            ArrayNode requiredFacts,
            ArrayNode optionalFacts,
            ArrayNode spans
    ) {}

    private Content readContent(JsonNode item, String path, List<FieldErrorDetail> errors) {
        return new Content(
                readText(item, "question", path, errors),
                readText(item, "expectedAnswer", path, errors),
                readFacts(item, "requiredFacts", true, path, errors),
                readFacts(item, "optionalFacts", false, path, errors),
                readSpans(item, path, errors));
    }

    private OffsetDateTime readDateTime(JsonNode body, String field, List<FieldErrorDetail> errors) {
        String value = readText(body, field, "", errors);
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            errors.add(new FieldErrorDetail(field, INVALID_FORMAT));
            return null;
        }
    }

    /** 앞뒤 공백을 뺀 글자. 없거나 빈칸이거나 글자가 아니면 오류를 적고 null */
    private String readText(JsonNode item, String field, String path, List<FieldErrorDetail> errors) {
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(path + field, REQUIRED));
            return null;
        }
        if (!node.isString()) {
            errors.add(new FieldErrorDetail(path + field, INVALID_FORMAT));
            return null;
        }
        String value = node.stringValue().strip();
        if (value.isEmpty()) {
            errors.add(new FieldErrorDetail(path + field, REQUIRED));
            return null;
        }
        return value;
    }

    /** 빈칸 아닌 문자열 배열. 필수 사실은 1개 이상, 부가 사실은 없으면 [] */
    private ArrayNode readFacts(
            JsonNode item,
            String field,
            boolean required,
            String path,
            List<FieldErrorDetail> errors
    ) {
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            if (required) errors.add(new FieldErrorDetail(path + field, REQUIRED));
            return objectMapper.createArrayNode();
        }
        if (!node.isArray()) {
            errors.add(new FieldErrorDetail(path + field, INVALID_FORMAT));
            return null;
        }
        if (required && node.isEmpty()) {
            errors.add(new FieldErrorDetail(path + field, REQUIRED));
            return null;
        }
        ArrayNode result = objectMapper.createArrayNode();
        for (int i = 0; i < node.size(); i++) {
            JsonNode fact = node.get(i);
            if (!fact.isString() || fact.stringValue().isBlank()) {
                errors.add(new FieldErrorDetail(path + field + "[" + i + "]", INVALID_FORMAT));
                continue;
            }
            result.add(fact.stringValue().strip());
        }
        return result;
    }

    /** 정답 구간 [{doc_id, start_char, end_char}]. 0 <= start_char < end_char */
    private ArrayNode readSpans(JsonNode item, String path, List<FieldErrorDetail> errors) {
        String field = "evidence_spans";
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(path + field, REQUIRED));
            return null;
        }
        if (!node.isArray()) {
            errors.add(new FieldErrorDetail(path + field, INVALID_FORMAT));
            return null;
        }

        ArrayNode result = objectMapper.createArrayNode();
        for (int i = 0; i < node.size(); i++) {
            ObjectNode span = readSpan(node.get(i), path + field + "[" + i + "]", errors);
            if (span != null) result.add(span);
        }

        return result;
    }

    // 정답 구간 하나. 틀린 칸이 있으면 errors에 적고 null
    private ObjectNode readSpan(JsonNode span, String path, List<FieldErrorDetail> errors) {
        if (!span.isObject()) {
            errors.add(new FieldErrorDetail(path, INVALID_FORMAT));
            return null;
        }

        String docId = readText(span, "doc_id", path + ".", errors);
        Integer start = readOffset(span, "start_char", path, errors);
        Integer end = readOffset(span, "end_char", path, errors);
        if (start != null && end != null && start >= end) {
            errors.add(new FieldErrorDetail(path + ".end_char", OUT_OF_RANGE));
            return null;
        }
        if (docId == null || start == null || end == null) return null;

        ObjectNode result = objectMapper.createObjectNode();
        result.put("doc_id", docId);
        result.put("start_char", start);
        result.put("end_char", end);

        return result;
    }

    private Integer readOffset(JsonNode span, String field, String path, List<FieldErrorDetail> errors) {
        JsonNode node = span.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(path + "." + field, REQUIRED));
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            errors.add(new FieldErrorDetail(path + "." + field, INVALID_FORMAT));
            return null;
        }
        if (node.intValue() < 0) {
            errors.add(new FieldErrorDetail(path + "." + field, OUT_OF_RANGE));
            return null;
        }
        return node.intValue();
    }

    private BusinessException invalid(List<FieldErrorDetail> errors, List<RowErrorDetail> rowErrors) {
        return new BusinessException(
                GOLDEN_SET_INVALID,
                errors.isEmpty() ? null : errors,
                rowErrors.isEmpty() ? null : rowErrors);
    }
}
