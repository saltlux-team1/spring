package com.nagalge.domain.knowledge.service;

import java.time.OffsetDateTime;
import java.util.List;

// 파일에서 뽑은 글. 가리기 전이라 저장하거나 로그에 남기지 않는다
record ExtractedText(List<Segment> segments, OffsetDateTime datedAt) {

    // 문단 하나 또는 표의 한 줄
    // header: 표의 줄이면 그 표의 제목 줄, 아니면 null
    // area + spot: 파일 안의 위치. 예: "시트 '단가표' " + "A2:B2", "" + "3쪽"
    // heading: 장이나 조 같은 문서의 제목이면 true
    record Segment(String text, String header, String area, String spot, boolean heading) {
        Segment(String text, String header, String area, String spot) {
            this(text, header, area, spot, false);
        }

        Segment(String text, String area, String spot) {
            this(text, null, area, spot, false);
        }
    }

    // 표의 칸 사이에 넣는 글자
    static final String CELL = " | ";

    // 글을 비교하고 저장하기 좋게 다듬는다. 안 보이는 글자가 끼면 가리기가 놓칠 수 있다
    static String clean(String raw) {
        if (raw == null) return "";
        var out = new StringBuilder(raw.length());
        raw.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (c == '\n') out.append('\n');
            else if (Character.isWhitespace(c) || Character.isSpaceChar(c)) out.append(' ');
            else if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE) return;
            else if (c >= 0xFF01 && c <= 0xFF5E) out.append((char) (c - 0xFEE0)); // 전각 숫자·기호
            else out.appendCodePoint(c);
        });
        return out.toString().replaceAll(" {2,}", " ").replaceAll(" ?\n[ \n]*", "\n").strip();
    }

    // 표의 칸 글. 줄바꿈과 칸 구분 글자를 없앤다
    static String cell(String raw) {
        return clean(raw).replace('\n', ' ').replace('|', '/');
    }

    // 칸들을 한 줄로 잇는다. 오른쪽 끝의 빈 칸은 뺀다
    static String row(List<String> cells) {
        int size = cells.size();
        while (size > 0 && cells.get(size - 1).isEmpty()) size--;
        return String.join(CELL, cells.subList(0, size));
    }
}
