package com.nagalge.domain.knowledge.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

// 파일 형식에 맞는 방법으로 글자를 뽑는다. 메일과 웹 문서는 kordoc이 읽지 못해 여기서 읽는다
@Component
@RequiredArgsConstructor
public class TextExtractor {
    private final KordocParser kordoc;
    private final EmlParser eml;
    private final HtmlParser html;

    // stillMine: 오래 걸리는 동안 가끔 부른다. 처리를 그만둬야 하면 예외를 던진다
    ExtractedText extract(Path file, String format, Runnable stillMine) {
        try {
            return switch (format) {
                case "eml" -> eml.parse(file);
                case "html" -> html.parse(file);
                default -> kordoc.parse(file, stillMine);
            };
        } catch (StackOverflowError e) {
            // 지나치게 깊게 겹친 문서
            throw MaterialProcessException.parseFailed();
        }
    }
}
