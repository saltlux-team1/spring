package com.nagalge.domain.material.service.chunk;

import com.nagalge.domain.material.service.parser.ExtractedText;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** 가린 글을 검색에 쓸 조각으로 나눈다. 문단·표의 줄·문장이 끝나는 곳에서 자르고, 앞 조각의 끝을 조금 겹친다 */
@Component
public class TextChunker {
    // 표의 제목 줄이 이보다 길면 조각마다 되풀이하지 않는다
    private static final int MAX_HEADER_LENGTH = 300;
    // 똑같은 제목이 이만큼 나오면 쪽마다 붙는 머리글로 본다
    private static final int REPEATED_HEADING_COUNT = 5;
    // 줄이 이만큼 있는 표는 한 줄을 조각 하나로 만든다
    private static final int BIG_TABLE_ROWS = 100;

    private final int size;
    private final int overlap;

    // start·end: 가린 글 전체(문단을 줄바꿈 하나로 이은 것)에서 조각의 글자 구간
    public record Chunk(
            int no,
            String content,
            String location,
            int start,
            int end
    ) {}

    public TextChunker(@Value("${nagalge.material.chunk-size:800}") int size,
                       @Value("${nagalge.material.chunk-overlap:100}") int overlap) {
        if (size < 100 || overlap < 0 || overlap >= size / 2) {
            throw new IllegalArgumentException("조각 크기와 겹침을 확인해 주세요.");
        }
        this.size = size;
        this.overlap = overlap;
    }

    public List<Chunk> split(List<Segment> given) {
        List<Segment> segments = dropRepeatedHeadings(given);
        // 문단을 줄바꿈 하나로 잇고, 문단마다 시작과 끝 자리를 적어 둔다
        var text = new StringBuilder();
        int[] starts = new int[segments.size()];
        int[] ends = new int[segments.size()];
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) {
                text.append('\n');
            }
            starts[i] = text.length();
            text.append(segments.get(i).text());
            ends[i] = text.length();
        }

        String[] rows = toBigTableRows(segments);
        var chunks = new ArrayList<Chunk>();
        int start = skipSpaces(text, 0);
        int first = 0;
        while (start < text.length()) {
            // first ~ last: 이번 조각에 들어가는 문단 번호
            while (ends[first] <= start) {
                first++;
            }
            int stop = ends[findSectionLast(segments, rows, first)];
            int end = rows[first] != null ? stop : findCut(text, ends, first, start, stop);
            int last = first;
            while (last + 1 < segments.size() && starts[last + 1] < end) {
                last++;
            }

            String content = rows[first] != null ? rows[first] : text.substring(start, end).strip();
            chunks.add(new Chunk(
                    chunks.size() + 1,
                    addTitles(content, segments, first, rows[first] != null),
                    toLocation(segments.get(first), segments.get(last)),
                    start,
                    end
            ));
            if (end >= text.length()) break;
            // 제목 묶음이 끝났으면 겹치지 않고 바로 이어서 시작한다
            int next = end >= stop ? end : findNextStart(text, segments, starts, first, last, start, end);
            start = skipSpaces(text, next);
        }

        return chunks;
    }

    private static int skipSpaces(CharSequence text, int from) {
        int start = from;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
            start++;
        }

        return start;
    }

    // 조각만 읽어도 무슨 내용인지 알 수 있게 문서 제목과 표의 제목 줄을 앞에 붙인다
    private static String addTitles(String content, List<Segment> segments, int first, boolean named) {
        String titled = content;
        String header = segments.get(first).header();
        // 큰 표의 줄은 칸마다 이름이 이미 붙어 있다
        if (!named && header != null && header.length() <= MAX_HEADER_LENGTH) {
            titled = header + "\n" + titled;
        }
        String title = findTitle(segments, first);
        if (title != null && title.length() <= MAX_HEADER_LENGTH) {
            titled = title + "\n" + titled;
        }

        return titled;
    }

    // 쪽마다 되풀이되는 머리글은 처음 한 번만 남긴다
    private static List<Segment> dropRepeatedHeadings(List<Segment> segments) {
        var counts = new HashMap<String, Integer>();
        for (Segment segment : segments) {
            if (segment.heading()) {
                counts.merge(segment.text(), 1, Integer::sum);
            }
        }

        var seen = new HashSet<String>();
        var kept = new ArrayList<Segment>();
        for (Segment segment : segments) {
            boolean repeated = segment.heading() && counts.get(segment.text()) >= REPEATED_HEADING_COUNT;
            if (!repeated || seen.add(segment.text())) {
                kept.add(segment);
            }
        }

        return kept;
    }

    // 큰 표의 줄은 "칸 이름: 값"으로 바꾼 글, 나머지는 null. 제목 줄이 같은 줄이 잇달아 있으면 같은 표다
    private String[] toBigTableRows(List<Segment> segments) {
        var rows = new String[segments.size()];
        int from = 0;
        while (from < rows.length) {
            String header = segments.get(from).header();
            int to = from + 1;
            while (to < rows.length && header != null && header.equals(segments.get(to).header())) {
                to++;
            }
            if (to - from >= BIG_TABLE_ROWS) {
                for (int i = from; i < to; i++) {
                    String row = toNamedCells(header, segments.get(i).text());
                    // 한 줄이 조각 크기보다 길면 예전처럼 나눈다
                    if (row.length() <= size) {
                        rows[i] = row;
                    }
                }
            }
            from = to;
        }
        return rows;
    }

    // "매장 | 재고"와 "파주 | 4"를 "매장: 파주, 재고: 4"로 바꾼다. 빈 칸은 뺀다
    private static String toNamedCells(String header, String row) {
        String[] names = ExtractedText.splitCells(header);
        String[] cells = ExtractedText.splitCells(row);
        var out = new ArrayList<String>();
        for (int i = 0; i < cells.length; i++) {
            String name = i < names.length ? names[i].strip() : "";
            String value = cells[i].strip();
            if (!value.isEmpty()) {
                out.add(name.isEmpty() ? value : name + ": " + value);
            }
        }
        return String.join(", ", out);
    }

    // first가 들어 있는 묶음의 마지막 문단 번호. 다음 제목이 나오기 바로 앞까지다
    private static int findSectionLast(List<Segment> segments, String[] rows, int first) {
        // 큰 표의 줄은 혼자서 한 묶음이다
        if (rows[first] != null) return first;
        int last = first;
        // 첫 제목보다 앞에 있는 글은 첫 제목과 한 묶음으로 본다
        if (segments.subList(0, first + 1).stream().noneMatch(Segment::heading)) {
            while (last + 1 < segments.size() && rows[last + 1] == null && !segments.get(last).heading()) {
                last++;
            }
        }
        // 제목이 잇달아 나오면(장 다음에 조) 한 묶음으로 본다
        while (last + 1 < segments.size() && rows[last + 1] == null
                && (segments.get(last).heading() || !segments.get(last + 1).heading())) {
            last++;
        }

        return last;
    }

    // 제목에서 떨어져 나온 조각이면 그 제목, 아니면 null
    private static String findTitle(List<Segment> segments, int first) {
        for (int i = first; i >= 0; i--) {
            if (segments.get(i).heading()) return i == first ? null : segments.get(i).text();
        }

        return null;
    }

    // 조각의 끝. 문단 끝, 문장 끝, 띄어쓰기 순서로 고른다
    private int findCut(CharSequence text, int[] ends, int first, int start, int stop) {
        int limit = start + size;
        int half = start + size / 2;
        if (limit >= stop) return stop;
        int paragraph = 0;
        for (int i = first; i < ends.length && ends[i] <= limit; i++) {
            paragraph = ends[i];
        }
        if (paragraph > half) return paragraph;
        for (int position = limit; position > half; position--) {
            boolean sentenceEnd = ".!?\n".indexOf(text.charAt(position - 1)) >= 0;
            if (sentenceEnd && Character.isWhitespace(text.charAt(position))) return position;
        }
        for (int position = limit; position > half; position--) {
            if (Character.isWhitespace(text.charAt(position))) return position;
        }

        return Character.isLowSurrogate(text.charAt(limit)) ? limit - 1 : limit;
    }

    // 다음 조각의 시작. 문단이나 표의 줄은 통째로 겹치고, 긴 문단은 띄어쓰기부터 겹친다
    private int findNextStart(CharSequence text, List<Segment> segments, int[] starts, int first, int last,
                              int start, int end) {
        int target = Math.max(start + 1, end - overlap);
        for (int i = first; i <= last; i++) {
            if (starts[i] >= target && starts[i] < end) return starts[i];
        }
        if (segments.get(last).header() != null) return end;
        for (int position = target; position < end; position++) {
            if (Character.isWhitespace(text.charAt(position))) return position + 1;
        }

        return end;
    }

    private static String toLocation(Segment from, Segment to) {
        String start = from.area() + from.spot();
        if (!from.area().equals(to.area())) return start + " ~ " + to.area() + to.spot();

        return from.spot().equals(to.spot()) ? start : start + " ~ " + to.spot();
    }
}
