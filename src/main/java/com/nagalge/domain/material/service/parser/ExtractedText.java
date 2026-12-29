package com.nagalge.domain.material.service.parser;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.regex.Pattern;

/** 파일에서 뽑은 글. 가리기 전이라 저장하거나 로그에 남기지 않는다 */
public record ExtractedText(List<Segment> segments, OffsetDateTime datedAt) {

    // 문단 하나 또는 표의 한 줄
    // header: 표의 줄이면 그 표의 제목 줄, 아니면 null
    // area + spot: 파일 안의 위치. 예: "시트 '단가표' " + "A2:B2", "" + "3쪽"
    // heading: 장이나 조 같은 문서의 제목이면 true
    public record Segment(String text, String header, String area, String spot, boolean heading) {
        public Segment(String text, String header, String area, String spot) {
            this(text, header, area, spot, false);
        }

        public Segment(String text, String area, String spot) {
            this(text, null, area, spot, false);
        }
    }

    // 표의 칸 사이에 넣는 글자
    public static final String CELL = " | ";

    // 글을 비교하고 저장하기 좋게 다듬는다. 안 보이는 글자가 끼면 가리기가 놓칠 수 있다
    public static String clean(String raw) {
        if (raw == null) return "";
        var out = new StringBuilder(raw.length());
        raw.codePoints().forEach(codePoint -> appendClean(out, codePoint));

        return out.toString().replaceAll(" {2,}", " ").replaceAll(" ?\n[ \n]*", "\n").strip();
    }

    private static void appendClean(StringBuilder out, int codePoint) {
        if (codePoint == '\n') {
            out.append('\n');
            return;
        }
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
            out.append(' ');
            return;
        }
        int type = Character.getType(codePoint);
        if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE) return;

        // 전각 숫자와 기호는 반각으로 바꾼다
        boolean fullWidth = codePoint >= 0xFF01 && codePoint <= 0xFF5E;
        out.appendCodePoint(fullWidth ? codePoint - 0xFEE0 : codePoint);
    }

    // 표의 칸 글. 줄바꿈과 칸 구분 글자를 없앤다
    static String cell(String raw) {
        return clean(raw).replace('\n', ' ').replace('|', '/');
    }

    // 칸들을 한 줄로 잇는다. 오른쪽 끝의 빈 칸은 뺀다
    static String row(List<String> cells) {
        int size = cells.size();
        while (size > 0 && cells.get(size - 1).isEmpty()) {
            size--;
        }
        return String.join(CELL, cells.subList(0, size));
    }

    // row로 이은 줄을 다시 칸으로 나눈다. 빈 칸도 자리를 지킨다
    public static String[] splitCells(String row) {
        return row.split(Pattern.quote(CELL), -1);
    }
}
