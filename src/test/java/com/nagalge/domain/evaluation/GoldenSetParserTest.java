package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.nagalge.domain.evaluation.dto.GoldenSetDto.Edit;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.Row;
import com.nagalge.domain.evaluation.service.GoldenSetParser;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.FieldErrorDetail;
import com.nagalge.global.response.RowErrorDetail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;

class GoldenSetParserTest {
    private final ObjectMapper json = new ObjectMapper();
    private final GoldenSetParser parser = new GoldenSetParser(json);

    /** 개발용 100 + 시험용 300 의 올바른 파일 */
    static ArrayNode validSet(ObjectMapper json) {
        ArrayNode rows = json.createArrayNode();
        for (int i = 0; i < 400; i++) {
            ObjectNode row = rows.addObject();
            row.put("purpose", i < 100 ? "dev" : "test");
            row.put("question", "질문 " + i);
            row.put("expectedAnswer", "답 " + i);
            row.putArray("requiredFacts").add("사실 " + i);
            row.putArray("optionalFacts");
            ObjectNode span = row.putArray("evidence_spans").addObject();
            span.put("doc_id", "4101");
            span.put("start_char", 120);
            span.put("end_char", 155);
        }
        return rows;
    }

    private byte[] bytes(Object value) {
        return json.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
    }

    private BusinessException failure(Object file) {
        byte[] content = file instanceof String s ? s.getBytes(StandardCharsets.UTF_8) : bytes(file);
        return catchThrowableOfType(BusinessException.class, () -> parser.parse(content));
    }

    @Test
    @DisplayName("개발용 100·시험용 300 문항이면 모두 돌려준다")
    void valid() {
        List<Row> rows = parser.parse(bytes(validSet(json)));

        assertThat(rows).hasSize(400);
        assertThat(rows).filteredOn(r -> r.purpose().equals("dev")).hasSize(100);
        Row first = rows.getFirst();
        assertThat(first.requiredFacts()).isEqualTo("[\"사실 0\"]");
        assertThat(first.optionalFacts()).isEqualTo("[]");
        assertThat(first.evidenceSpans()).isEqualTo("[{\"doc_id\":\"4101\",\"start_char\":120,\"end_char\":155}]");
    }

    @Test
    @DisplayName("부가 사실이 없으면 빈 배열로 채우고, 글자 앞뒤 공백은 뺀다")
    void optionalFactsDefault() {
        ArrayNode set = validSet(json);
        ObjectNode row = (ObjectNode) set.get(0);
        row.remove("optionalFacts");
        row.put("question", "  공백 질문  ");

        Row first = parser.parse(bytes(set)).getFirst();

        assertThat(first.optionalFacts()).isEqualTo("[]");
        assertThat(first.question()).isEqualTo("공백 질문");
    }

    @Test
    @DisplayName("JSON 배열이 아니면 file 형식 오류")
    void notArray() {
        assertThat(failure("{\"purpose\":\"dev\"}").getErrors())
                .containsExactly(new FieldErrorDetail("file", "invalid_format"));
        assertThat(failure("not json").getErrorCode()).isEqualTo(ErrorCode.GOLDEN_SET_INVALID);
    }

    @Test
    @DisplayName("필수 값·사실 배열·정답 구간이 틀리면 문항 번호(1부터)와 이유를 준다")
    void rowFields() {
        ArrayNode set = validSet(json);
        ObjectNode row = (ObjectNode) set.get(11);
        row.put("expectedAnswer", " ");
        row.putArray("requiredFacts");
        row.putArray("optionalFacts").add("");
        ((ObjectNode) row.get("evidence_spans").get(0)).put("end_char", 100);
        ((ObjectNode) set.get(1)).put("purpose", "prod");

        BusinessException e = failure(set);

        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GOLDEN_SET_INVALID);
        assertThat(e.getErrors()).contains(
                new FieldErrorDetail("rows[12].expectedAnswer", "required"),
                new FieldErrorDetail("rows[12].requiredFacts", "required"),
                new FieldErrorDetail("rows[12].optionalFacts[0]", "invalid_format"),
                new FieldErrorDetail("rows[12].evidence_spans[0].end_char", "out_of_range"),
                new FieldErrorDetail("rows[2].purpose", "invalid_format"),
                new FieldErrorDetail("devCount", "count_mismatch"));
        assertThat(e.getRowErrors()).isNull();
    }

    @Test
    @DisplayName("용도별 문항 수가 기준과 다르면 count_mismatch")
    void counts() {
        ArrayNode set = validSet(json);
        set.remove(399);

        assertThat(failure(set).getErrors())
                .containsExactly(new FieldErrorDetail("testCount", "count_mismatch"));
    }

    @Test
    @DisplayName("용도가 달라도 같은 질문이면 뒤 문항을 DUPLICATE_QUESTION 으로 표시한다")
    void duplicate() {
        ArrayNode set = validSet(json);
        ((ObjectNode) set.get(150)).put("question", "질문 3 ");

        BusinessException e = failure(set);

        assertThat(e.getErrors()).isNull();
        assertThat(e.getRowErrors()).containsExactly(new RowErrorDetail(151, "DUPLICATE_QUESTION"));
    }

    /** API-053 의 올바른 본문 */
    static ObjectNode validEdit(ObjectMapper json) {
        ObjectNode body = (ObjectNode) validSet(json).get(0);
        body.remove("purpose");
        body.put("baseUpdatedAt", "2026-12-14T10:00:00.123456+09:00");
        return body;
    }

    private List<FieldErrorDetail> editErrors(ObjectNode body) {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> parser.parseEdit(body));
        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        return e.getErrors();
    }

    @Test
    @DisplayName("API-053 올바른 본문이면 공백을 뺀 내용과 기준 시각을 준다. 정답 구간은 빈 배열도 된다")
    void edit() {
        ObjectNode body = validEdit(json);
        body.put("question", "  고친 질문 ");
        body.putArray("evidence_spans");

        assertThat(parser.parseEdit(body)).isEqualTo(new Edit("고친 질문", "답 0", "[\"사실 0\"]", "[]", "[]",
                OffsetDateTime.parse("2026-12-14T10:00:00.123456+09:00")));
    }

    @Test
    @DisplayName("API-053 칸이 모두 없으면 칸마다 required 를 준다")
    void editRequired() {
        assertThat(editErrors(json.createObjectNode())).containsExactlyInAnyOrder(
                new FieldErrorDetail("question", "required"),
                new FieldErrorDetail("expectedAnswer", "required"),
                new FieldErrorDetail("requiredFacts", "required"),
                new FieldErrorDetail("optionalFacts", "required"),
                new FieldErrorDetail("evidence_spans", "required"),
                new FieldErrorDetail("baseUpdatedAt", "required"));
    }

    @Test
    @DisplayName("API-053 틀린 칸은 문항 번호 없이 칸 이름으로 알려 준다")
    void editInvalid() {
        ObjectNode body = validEdit(json);
        body.putArray("requiredFacts");
        body.putArray("optionalFacts").add(" ");
        ((ObjectNode) body.get("evidence_spans").get(0)).put("end_char", 120);
        body.put("baseUpdatedAt", "2026-12-14");

        assertThat(editErrors(body)).containsExactlyInAnyOrder(
                new FieldErrorDetail("requiredFacts", "required"),
                new FieldErrorDetail("optionalFacts[0]", "invalid_format"),
                new FieldErrorDetail("evidence_spans[0].end_char", "out_of_range"),
                new FieldErrorDetail("baseUpdatedAt", "invalid_format"));
    }

    @Test
    @DisplayName("API-053 본문이 객체가 아니면 VALIDATION_FAILED")
    void editNotObject() {
        assertThat(catchThrowableOfType(BusinessException.class, () -> parser.parseEdit(json.createArrayNode()))
                .getErrorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
