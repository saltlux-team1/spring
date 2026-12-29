package com.nagalge.domain.material.service.chunk;

import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TextChunkerTest {
    private final TextChunker chunker = new TextChunker(200, 40);

    @Test
    @DisplayName("짧은 글은 한 조각으로 묶고 위치 범위를 남긴다")
    void keepsShortTextTogetherWithLocationRange() {
        var chunks = chunker.split(List.of(new Segment("제목", "", "1쪽"), new Segment("본문이다.", "", "2쪽")));
        assertEquals(List.of(new TextChunker.Chunk(1, "제목\n본문이다.", "1쪽 ~ 2쪽", 0, 8)), chunks);
        assertEquals(List.of(), chunker.split(List.of()));
    }

    @Test
    @DisplayName("긴 글은 빠진 곳 없이 문장 끝에서 나눈다")
    void coversLongTextWithoutGapsAndCutsAtSentences() {
        String text = "거래처에 매달 단가표를 보내고 답을 받는다. ".repeat(60).strip();
        var chunks = chunker.split(List.of(new Segment(text, "", "1쪽")));
        assertEquals(0, chunks.getFirst().start());
        assertEquals(text.length(), chunks.getLast().end());
        for (int i = 0; i < chunks.size(); i++) {
            var c = chunks.get(i);
            assertEquals(i + 1, c.no());
            assertTrue(c.content().length() <= 200);
            assertEquals(text.substring(c.start(), c.end()).strip(), c.content());
            assertTrue(c.content().endsWith("."));
            if (i > 0) {
                assertTrue(c.start() <= chunks.get(i - 1).end() + 1, "빠진 글이 없어야 한다");
                assertTrue(c.start() > chunks.get(i - 1).start());
            }
        }
    }

    @Test
    @DisplayName("띄어쓰기가 없는 글도 글자가 깨지지 않게 나눈다")
    void textWithoutSpacesIsStillSplit() {
        String text = "가😀".repeat(500);
        var chunks = chunker.split(List.of(new Segment(text, "", "1쪽")));
        assertEquals(text, String.join("", chunks.stream().map(TextChunker.Chunk::content).toList()));
        for (var c : chunks) assertFalse(Character.isLowSurrogate(c.content().charAt(0)));
    }

    @Test
    @DisplayName("표를 나누면 제목 줄을 다시 붙이고, 줄 중간은 자르지 않는다")
    void repeatsTableHeaderAndNeverCutsRows() {
        String header = "거래처 | 단가";
        var rows = new ArrayList<Segment>();
        rows.add(new Segment(header, "시트 '단가표' ", "A1:B1"));
        for (int i = 2; i <= 60; i++) rows.add(new Segment("거래처" + i + " | " + i * 100, header, "시트 '단가표' ", "A" + i + ":B" + i));
        var chunks = chunker.split(rows);
        assertTrue(chunks.size() > 3);
        assertTrue(chunks.getFirst().location().startsWith("시트 '단가표' A1:B1 ~ A"));
        for (var c : chunks) {
            assertTrue(c.content().startsWith(header + "\n"));
            for (String line : c.content().split("\n")) assertTrue(line.matches("거래처\\d* \\| (단가|\\d+)"), line);
        }
        assertTrue(chunks.getLast().content().endsWith("거래처60 | 6000"));
    }

    @Test
    @DisplayName("제목에서 나누고, 이어지는 조각에도 제목을 붙인다")
    void cutsAtHeadingsAndRepeatsThem() {
        String body = "주문은 조리 전에 취소할 수 있다. ".repeat(20).strip();
        var chunks = chunker.split(List.of(
                new Segment("운영 규정 안내", "", "1쪽"),
                new Segment("제11조 (취소)", null, "", "1쪽", true),
                new Segment(body, "", "1쪽"),
                new Segment("제12조 (환불)", null, "", "2쪽", true),
                new Segment("환불은 3일 걸린다.", "", "2쪽")));
        assertTrue(chunks.size() > 2);
        assertTrue(chunks.getFirst().content().startsWith("운영 규정 안내\n제11조 (취소)\n"));
        for (int i = 1; i < chunks.size() - 1; i++)
            assertTrue(chunks.get(i).content().startsWith("제11조 (취소)\n"));
        assertEquals("제12조 (환불)\n환불은 3일 걸린다.", chunks.getLast().content());
    }

    @Test
    @DisplayName("쪽마다 되풀이되는 제목은 한 번만 남긴다")
    void keepsRepeatedPageHeadingOnce() {
        var segments = new ArrayList<Segment>();
        for (int i = 1; i <= 5; i++) {
            segments.add(new Segment("작업 절차서", null, "", i + "쪽", true));
            segments.add(new Segment("작업 " + i, null, "", i + "쪽", true));
            segments.add(new Segment("순서를 기록한다.", "", i + "쪽"));
        }
        var contents = chunker.split(segments).stream().map(TextChunker.Chunk::content).toList();
        assertEquals(5, contents.size());
        assertEquals("작업 절차서\n작업 1\n순서를 기록한다.", contents.get(0));
        assertEquals("작업 2\n순서를 기록한다.", contents.get(1));
    }

    @Test
    @DisplayName("큰 표는 한 줄을 한 조각으로 만든다")
    void makesOneChunkPerRowOfBigTable() {
        String header = "매장 | 색 | 재고";
        var segments = new ArrayList<Segment>();
        segments.add(new Segment(header, "", "1쪽"));
        for (int i = 1; i <= 100; i++) segments.add(new Segment("매장" + i + " |  | " + i, header, "", "1쪽"));
        segments.set(50, new Segment("긴 줄 " + "가나다 ".repeat(100).strip() + " |  | 50", header, "", "1쪽"));
        segments.add(new Segment("표 다음 글", "", "2쪽"));
        var contents = chunker.split(segments).stream().map(TextChunker.Chunk::content).toList();
        assertEquals(header, contents.get(0));
        assertEquals("매장: 매장1, 재고: 1", contents.get(1));
        assertTrue(contents.contains("매장: 매장49, 재고: 49"));
        assertTrue(contents.contains("매장: 매장51, 재고: 51"));
        assertTrue(contents.stream().anyMatch(c -> c.startsWith(header + "\n긴 줄")));
        assertTrue(contents.stream().allMatch(c -> c.length() <= 200 + header.length() + 1));
        assertEquals("표 다음 글", contents.getLast());
    }
}
