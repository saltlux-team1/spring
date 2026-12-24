package com.nagalge.domain.evaluation.service;

import static com.nagalge.global.exception.ErrorCode.GOLDEN_SET_INVALID;
import static com.nagalge.global.exception.ErrorCode.VALIDATION_FAILED;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.Edit;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.Row;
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
    public static final Map<String, Integer> REQUIRED_COUNTS = Map.of("dev", 100, "test", 300);

    private final ObjectMapper json;

    public GoldenSetParser(ObjectMapper json) {
        this.json = json;
    }

    public List<Row> parse(byte[] file) {
        JsonNode root;
        try {
            root = json.readTree(file);
        } catch (JacksonException e) {
            throw invalid(List.of(new FieldErrorDetail("file", "invalid_format")), null);
        }
        if (root == null || !root.isArray()) {
            throw invalid(List.of(new FieldErrorDetail("file", "invalid_format")), null);
        }

        List<FieldErrorDetail> errors = new ArrayList<>();
        List<RowErrorDetail> rowErrors = new ArrayList<>();
        List<Row> rows = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        Set<String> questions = new HashSet<>();

        for (int i = 0; i < root.size(); i++) {
            int no = i + 1;
            String at = "rows[" + no + "].";
            JsonNode item = root.get(i);
            if (!item.isObject()) {
                errors.add(new FieldErrorDetail("rows[" + no + "]", "invalid_format"));
                continue;
            }
            int before = errors.size();

            String purpose = text(item, "purpose", at, errors);
            if (purpose != null && !REQUIRED_COUNTS.containsKey(purpose)) {
                errors.add(new FieldErrorDetail(at + "purpose", "invalid_format"));
                purpose = null;
            }
            Content c = content(item, at, errors);

            if (purpose != null) counts.merge(purpose, 1, Integer::sum);
            // 용도가 달라도 같은 질문은 둘 수 없다. 나중에 나온 문항을 표시한다
            if (c.question() != null && !questions.add(c.question())) {
                rowErrors.add(new RowErrorDetail(no, "DUPLICATE_QUESTION"));
            }
            if (errors.size() == before) {
                rows.add(new Row(purpose, c.question(), c.expectedAnswer(), json.writeValueAsString(c.requiredFacts()),
                        json.writeValueAsString(c.optionalFacts()), json.writeValueAsString(c.spans())));
            }
        }

        REQUIRED_COUNTS.forEach((purpose, required) -> {
            if (counts.getOrDefault(purpose, 0).intValue() != required.intValue()) {
                errors.add(new FieldErrorDetail(purpose + "Count", "count_mismatch"));
            }
        });

        if (!errors.isEmpty() || !rowErrors.isEmpty()) {
            throw invalid(errors, rowErrors);
        }
        return rows;
    }

    /** API-053 본문을 검증한다. 틀리면 VALIDATION_FAILED. 용도는 바꿀 수 없으므로 읽지 않는다 */
    public Edit parseEdit(JsonNode body) {
        if (body == null || !body.isObject()) throw new BusinessException(VALIDATION_FAILED);
        List<FieldErrorDetail> errors = new ArrayList<>();
        Content c = content(body, "", errors);
        // 파일(API-051)과 달리 부가 사실도 꼭 보내야 한다. 빠뜨린 요청이 기존 부가 사실을 지우지 않게 한다
        if (!body.hasNonNull("optionalFacts")) errors.add(new FieldErrorDetail("optionalFacts", "required"));
        OffsetDateTime base = dateTime(body, "baseUpdatedAt", errors);
        if (!errors.isEmpty()) throw new BusinessException(VALIDATION_FAILED, errors, null);
        return new Edit(c.question(), c.expectedAnswer(), json.writeValueAsString(c.requiredFacts()),
                json.writeValueAsString(c.optionalFacts()), json.writeValueAsString(c.spans()), base);
    }

    /** 용도를 뺀 문항 내용. 틀린 칸은 errors 에 적는다 */
    private record Content(String question, String expectedAnswer, ArrayNode requiredFacts,
                           ArrayNode optionalFacts, ArrayNode spans) {}

    private Content content(JsonNode item, String at, List<FieldErrorDetail> errors) {
        return new Content(text(item, "question", at, errors), text(item, "expectedAnswer", at, errors),
                facts(item, "requiredFacts", true, at, errors), facts(item, "optionalFacts", false, at, errors),
                spans(item, at, errors));
    }

    private OffsetDateTime dateTime(JsonNode body, String field, List<FieldErrorDetail> errors) {
        String value = text(body, field, "", errors);
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            errors.add(new FieldErrorDetail(field, "invalid_format"));
            return null;
        }
    }

    /** 앞뒤 공백을 뺀 글자. 없거나 빈칸이거나 글자가 아니면 오류를 적고 null */
    private String text(JsonNode item, String field, String at, List<FieldErrorDetail> errors) {
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(at + field, "required"));
            return null;
        }
        if (!node.isString()) {
            errors.add(new FieldErrorDetail(at + field, "invalid_format"));
            return null;
        }
        String value = node.stringValue().strip();
        if (value.isEmpty()) {
            errors.add(new FieldErrorDetail(at + field, "required"));
            return null;
        }
        return value;
    }

    /** 빈칸 아닌 문자열 배열. 필수 사실은 1개 이상, 부가 사실은 없으면 [] */
    private ArrayNode facts(JsonNode item, String field, boolean required, String at,
                            List<FieldErrorDetail> errors) {
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            if (required) errors.add(new FieldErrorDetail(at + field, "required"));
            return json.createArrayNode();
        }
        if (!node.isArray()) {
            errors.add(new FieldErrorDetail(at + field, "invalid_format"));
            return null;
        }
        if (required && node.isEmpty()) {
            errors.add(new FieldErrorDetail(at + field, "required"));
            return null;
        }
        ArrayNode result = json.createArrayNode();
        for (int i = 0; i < node.size(); i++) {
            JsonNode fact = node.get(i);
            if (!fact.isString() || fact.stringValue().isBlank()) {
                errors.add(new FieldErrorDetail(at + field + "[" + i + "]", "invalid_format"));
                continue;
            }
            result.add(fact.stringValue().strip());
        }
        return result;
    }

    /** 정답 구간 [{doc_id, start_char, end_char}]. 0 <= start_char < end_char */
    private ArrayNode spans(JsonNode item, String at, List<FieldErrorDetail> errors) {
        String field = "evidence_spans";
        JsonNode node = item.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(at + field, "required"));
            return null;
        }
        if (!node.isArray()) {
            errors.add(new FieldErrorDetail(at + field, "invalid_format"));
            return null;
        }
        ArrayNode result = json.createArrayNode();
        for (int i = 0; i < node.size(); i++) {
            String path = at + field + "[" + i + "]";
            JsonNode span = node.get(i);
            if (!span.isObject()) {
                errors.add(new FieldErrorDetail(path, "invalid_format"));
                continue;
            }
            JsonNode docId = span.get("doc_id");
            boolean ok = true;
            if (docId == null || docId.isNull() || (docId.isString() && docId.stringValue().isBlank())) {
                errors.add(new FieldErrorDetail(path + ".doc_id", "required"));
                ok = false;
            } else if (!docId.isString()) {
                errors.add(new FieldErrorDetail(path + ".doc_id", "invalid_format"));
                ok = false;
            }
            Integer start = offset(span, "start_char", path, errors);
            Integer end = offset(span, "end_char", path, errors);
            if (start != null && end != null && start >= end) {
                errors.add(new FieldErrorDetail(path + ".end_char", "out_of_range"));
                ok = false;
            }
            if (ok && start != null && end != null) {
                ObjectNode clean = result.addObject();
                clean.put("doc_id", docId.stringValue().strip());
                clean.put("start_char", start);
                clean.put("end_char", end);
            }
        }
        return result;
    }

    private Integer offset(JsonNode span, String field, String path, List<FieldErrorDetail> errors) {
        JsonNode node = span.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldErrorDetail(path + "." + field, "required"));
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            errors.add(new FieldErrorDetail(path + "." + field, "invalid_format"));
            return null;
        }
        if (node.intValue() < 0) {
            errors.add(new FieldErrorDetail(path + "." + field, "out_of_range"));
            return null;
        }
        return node.intValue();
    }

    private BusinessException invalid(List<FieldErrorDetail> errors, List<RowErrorDetail> rowErrors) {
        return new BusinessException(GOLDEN_SET_INVALID,
                errors == null || errors.isEmpty() ? null : errors,
                rowErrors == null || rowErrors.isEmpty() ? null : rowErrors);
    }
}
