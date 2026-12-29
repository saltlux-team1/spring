package com.nagalge.domain.material.service.parser;

import com.nagalge.domain.material.exception.MaterialProcessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/** 파일 형식에 맞는 방법으로 글자를 뽑는다. 메일과 웹 문서는 kordoc이 읽지 못해 여기서 읽는다 */
@Component
@RequiredArgsConstructor
public class TextExtractor {
    private final KordocParser kordocParser;
    private final EmlParser emlParser;
    private final HtmlParser htmlParser;

    // stillMine: 오래 걸리는 동안 가끔 부른다. 처리를 그만둬야 하면 예외를 던진다
    public ExtractedText extract(Path file, String format, Runnable stillMine) {
        try {
            return switch (format) {
                case "eml" -> emlParser.parse(file);
                case "html" -> htmlParser.parse(file);
                default -> kordocParser.parse(file, stillMine);
            };
        } catch (StackOverflowError e) {
            // 지나치게 깊게 겹친 문서
            throw MaterialProcessException.parseFailed();
        }
    }
}
