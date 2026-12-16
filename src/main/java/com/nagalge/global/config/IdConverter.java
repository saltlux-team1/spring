package com.nagalge.global.config;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

// API의 문자열 ID와 PostgreSQL bigint 사이의 변환
@Converter
public class IdConverter implements AttributeConverter<String, Long> {
    public Long convertToDatabaseColumn(String value) {
        return value == null ? null : Long.valueOf(value);
    }

    public String convertToEntityAttribute(Long id) {
        return id == null ? null : id.toString();
    }
}
