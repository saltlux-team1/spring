package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.service.ExtractedText.Segment;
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

// 웹 문서의 문단과 표를 순서대로 읽는다. 주소를 불러오거나 스크립트를 실행하지 않는다
@Component
public class HtmlParser {
    private static final Charset KOREAN = Charset.forName("MS949");

    ExtractedText parse(Path file) {
        try {
            Document doc;
            try (var in = Files.newInputStream(file)) {
                doc = Jsoup.parse(in, null, "");
            }
            // 글자 집합을 적지 않은 옛 한글 문서는 UTF-8로 읽으면 깨진다
            if (doc.text().indexOf('\uFFFD') >= 0) {
                try (var in = Files.newInputStream(file)) {
                    Document korean = Jsoup.parse(in, KOREAN.name(), "");
                    if (korean.text().indexOf('\uFFFD') < 0) doc = korean;
                }
            }
            return new ExtractedText(segments(doc, "문단 "), null);
        } catch (IOException e) {
            throw new MaterialProcessException(MaterialProcessException.STORAGE_UNAVAILABLE, true);
        }
    }

    // 메일의 HTML 본문도 같은 방법으로 읽는다
    static List<Segment> segments(Document doc, String spot) {
        doc.select("script, style, noscript, template").remove();
        var out = new ArrayList<Segment>();
        String title = ExtractedText.clean(doc.title());
        if (!title.isEmpty()) out.add(new Segment(title, "", "제목"));
        walk(doc.body(), out, spot);
        return out;
    }

    private static void walk(Element parent, List<Segment> out, String spot) {
        var line = new StringBuilder();
        for (Node node : parent.childNodes()) {
            if (node instanceof TextNode text) {
                line.append(text.getWholeText().replaceAll("\\s+", " "));
            } else if (node instanceof Element e) {
                if (e.normalName().equals("br")) {
                    line.append('\n');
                } else if (!e.isBlock() && e.children().stream().noneMatch(HtmlParser::hasBlock)) {
                    line.append(e.wholeText().replaceAll("\\s+", " "));
                } else {
                    flush(line, out, spot);
                    if (e.normalName().equals("table") && e.select("table").size() == 1) table(e, out, spot);
                    else if (e.normalName().equals("pre")) add(e.wholeText(), null, out, spot);
                    else if (e.normalName().matches("h[1-6]")) heading(e, out, spot);
                    else walk(e, out, spot);
                }
            }
        }
        flush(line, out, spot);
    }

    // h1~h6은 제목이다
    private static void heading(Element e, List<Segment> out, String spot) {
        String text = ExtractedText.clean(e.text());
        if (!text.isEmpty()) out.add(new Segment(text, null, "", spot + (out.size() + 1), true));
    }

    private static boolean hasBlock(Element e) {
        return e.isBlock() || e.children().stream().anyMatch(HtmlParser::hasBlock);
    }

    private static void flush(StringBuilder line, List<Segment> out, String spot) {
        add(line.toString(), null, out, spot);
        line.setLength(0);
    }

    private static void table(Element table, List<Segment> out, String spot) {
        table.select("caption").forEach(c -> add(c.text(), null, out, spot));
        String header = null;
        for (Element tr : table.select("tr")) {
            String row = ExtractedText.row(tr.select("> th, > td").stream()
                    .map(c -> ExtractedText.cell(c.text())).toList());
            if (row.isBlank()) continue;
            add(row, header, out, spot);
            // 왼쪽 칸이 이름인 표(보낸 사람 | 홍길동)는 첫 줄이 제목 줄이 아니다
            boolean leftNames = !tr.select("> th").isEmpty() && !tr.select("> td").isEmpty();
            if (header == null && !leftNames) header = row;
        }
    }

    private static void add(String raw, String header, List<Segment> out, String spot) {
        String text = ExtractedText.clean(raw);
        if (!text.isEmpty()) out.add(new Segment(text, header, "", spot + (out.size() + 1)));
    }
}
