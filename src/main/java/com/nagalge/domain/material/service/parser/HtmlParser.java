package com.nagalge.domain.material.service.parser;

import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 웹 문서의 문단과 표를 순서대로 읽는다. 주소를 불러오거나 스크립트를 실행하지 않는다 */
@Component
public class HtmlParser {
    private static final Charset KOREAN = Charset.forName("MS949");

    ExtractedText parse(Path file) {
        try {
            Document document;
            try (var in = Files.newInputStream(file)) {
                document = Jsoup.parse(in, null, "");
            }
            // 글자 집합을 적지 않은 옛 한글 문서는 UTF-8로 읽으면 깨진다
            if (document.text().indexOf('\uFFFD') >= 0) {
                try (var in = Files.newInputStream(file)) {
                    Document korean = Jsoup.parse(in, KOREAN.name(), "");
                    if (korean.text().indexOf('\uFFFD') < 0) {
                        document = korean;
                    }
                }
            }
            return new ExtractedText(toSegments(document, "문단 "), null);
        } catch (IOException e) {
            throw MaterialProcessException.storageUnavailable();
        }
    }

    // 메일의 HTML 본문도 같은 방법으로 읽는다
    static List<Segment> toSegments(Document document, String spot) {
        document.select("script, style, noscript, template").remove();
        var out = new ArrayList<Segment>();
        String title = ExtractedText.clean(document.title());
        if (!title.isEmpty()) {
            out.add(new Segment(title, "", "제목"));
        }
        walk(document.body(), out, spot);
        return out;
    }

    private static void walk(Element parent, List<Segment> out, String spot) {
        var line = new StringBuilder();
        for (Node node : parent.childNodes()) {
            if (node instanceof TextNode text) {
                line.append(text.getWholeText().replaceAll("\\s+", " "));
            } else if (node instanceof Element element) {
                walkElement(element, line, out, spot);
            }
        }
        flush(line, out, spot);
    }

    // line: 아직 문단으로 끝나지 않은 글. 문단을 나누는 태그를 만나면 먼저 내보낸다
    private static void walkElement(Element element, StringBuilder line, List<Segment> out, String spot) {
        String tag = element.normalName();
        if (tag.equals("br")) {
            line.append('\n');
            return;
        }
        if (!hasBlock(element)) {
            line.append(element.wholeText().replaceAll("\\s+", " "));
            return;
        }

        flush(line, out, spot);
        if (tag.equals("table") && element.select("table").size() == 1) {
            addTable(element, out, spot);
        } else if (tag.equals("pre")) {
            add(element.wholeText(), null, out, spot);
        } else if (tag.matches("h[1-6]")) {
            addHeading(element, out, spot);
        } else {
            walk(element, out, spot);
        }
    }

    // h1~h6은 제목이다
    private static void addHeading(Element element, List<Segment> out, String spot) {
        String text = ExtractedText.clean(element.text());
        if (!text.isEmpty()) {
            out.add(new Segment(text, null, "", spot + (out.size() + 1), true));
        }
    }

    private static boolean hasBlock(Element element) {
        return element.isBlock() || element.children().stream().anyMatch(HtmlParser::hasBlock);
    }

    private static void flush(StringBuilder line, List<Segment> out, String spot) {
        add(line.toString(), null, out, spot);
        line.setLength(0);
    }

    private static void addTable(Element table, List<Segment> out, String spot) {
        table.select("caption").forEach(caption -> add(caption.text(), null, out, spot));
        String header = null;
        for (Element tr : table.select("tr")) {
            String row = ExtractedText.row(tr.select("> th, > td").stream()
                    .map(cell -> ExtractedText.cell(cell.text())).toList());
            if (row.isBlank()) continue;
            add(row, header, out, spot);
            // 왼쪽 칸이 이름인 표(보낸 사람 | 홍길동)는 첫 줄이 제목 줄이 아니다
            boolean leftNames = !tr.select("> th").isEmpty() && !tr.select("> td").isEmpty();
            if (header == null && !leftNames) {
                header = row;
            }
        }
    }

    private static void add(String raw, String header, List<Segment> out, String spot) {
        String text = ExtractedText.clean(raw);
        if (!text.isEmpty()) {
            out.add(new Segment(text, header, "", spot + (out.size() + 1)));
        }
    }
}
