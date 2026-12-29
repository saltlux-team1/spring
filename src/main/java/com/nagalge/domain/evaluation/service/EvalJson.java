package com.nagalge.domain.evaluation.service;

import com.nagalge.domain.evaluation.dto.EvalAiDto.FactJudgement;
import com.nagalge.domain.evaluation.dto.EvalAiDto.Span;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** 평가 결과 행의 jsonb 칸(사실, 구간, 판정)을 읽는다 */
final class EvalJson {
    static final TypeReference<List<String>> FACTS = new TypeReference<>() {};
    static final TypeReference<List<Span>> SPANS = new TypeReference<>() {};
    static final TypeReference<List<FactJudgement>> JUDGEMENTS = new TypeReference<>() {};

    private EvalJson() {}

    /** 칸이 비어 있으면(null) 빈 목록 */
    static <T> List<T> readList(ObjectMapper objectMapper, String json, TypeReference<List<T>> type) {
        return json == null ? List.of() : objectMapper.readValue(json, type);
    }
}
