package com.nagalge.domain.material.service.parser;

import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TextExtractorTest {
    @TempDir Path dir;

    // 진짜 kordoc 대신, 받은 파일의 내용을 그대로 결과로 내보내는 명령을 쓴다
    private ExtractedText kordoc(String output) throws Exception {
        return kordoc("cat \"$1\"", output, Duration.ofSeconds(30), () -> { });
    }

    private ExtractedText kordoc(String script, String output, Duration timeout, Runnable stillMine) throws Exception {
        Path cli = Files.writeString(dir.resolve("kordoc.sh"), script);
        Path file = Files.writeString(dir.resolve("file"), output);
        String shell = System.getenv().getOrDefault("TEST_KORDOC_SHELL", "/bin/sh");
        return new KordocParser(shell, cli.toString(), timeout, new JsonMapper()).parse(file, stillMine);
    }

    private static String code(org.junit.jupiter.api.function.Executable work) {
        return assertThrows(MaterialProcessException.class, work).getCode();
    }

    @Test
    @DisplayName("엑셀은 칸 위치를 남기고, 합친 칸의 글은 아래 줄에도 넣는다")
    void readsSheetsWithCellRangesAndMergedCells() throws Exception {
        var result = kordoc("""
                {"success":true,"fileType":"xlsx","blocks":[
                 {"type":"heading","text":"단가표","level":2,"pageNumber":1},
                 {"type":"table","pageNumber":1,"table":{"sourceRows":[0,2,3],"sourceCols":[1,2],"cells":[
                   [{"text":"거래처"},{"text":"단가"}],
                   [{"text":"한빛상사","rowSpan":2},{"text":"1200"}],
                   [{"text":""},{"text":"1300"}]]}},
                 {"type":"heading","text":"빈 시트","level":2,"pageNumber":2}],
                 "metadata":{"modifiedAt":"2026-12-01T00:00:00Z"}}
                """);
        String area = "시트 '단가표' ";
        assertEquals(List.of(new Segment("단가표", area, "제목"),
                new Segment("거래처 | 단가", area, "B1:C1"),
                new Segment("한빛상사 | 1200", "거래처 | 단가", area, "B3:C3"),
                new Segment("한빛상사 | 1300", "거래처 | 단가", area, "B4:C4")), result.segments());
        assertEquals(OffsetDateTime.parse("2026-12-01T00:00:00Z"), result.datedAt());
        assertEquals("AA", KordocParser.column(26));
    }

    @Test
    @DisplayName("두 줄로 된 표 제목을 한 줄로 합친다")
    void joinsTwoHeaderRows() throws Exception {
        var result = kordoc("""
            {"success":true,"fileType":"xlsx","blocks":[
             {"type":"heading","text":"재고","level":2,"pageNumber":1},
             {"type":"table","pageNumber":1,"table":{"cells":[
               [{"text":"매장 정보","colSpan":2},{"text":""},{"text":"기간 판매"}],
               [{"text":"매장"},{"text":"매장명"},{"text":"수량"}],
               [{"text":"DR013"},{"text":"파주"},{"text":"5"}]]}}]}
            """);
        assertEquals("매장 정보 매장 | 매장명 | 기간 판매 수량", result.segments().getLast().header());
    }

    @Test
    @DisplayName("PDF에서 장과 조의 제목을 구분한다")
    void marksHeadings() throws Exception {
        var result = kordoc("""
                {"success":true,"fileType":"pdf","blocks":[
                 {"type":"heading","text":"제1장 매장 이용","pageNumber":1},
                 {"type":"paragraph","text":"제3조 (좌석과 이용 시간)","pageNumber":1},
                 {"type":"paragraph","text":"제3조에 따라 좌석은 44석이다.","pageNumber":1}]}""");
        assertEquals(List.of(true, true, false), result.segments().stream().map(Segment::heading).toList());
    }

    @Test
    @DisplayName("PDF는 쪽 번호를 남기고 그림은 뺀다")
    void readsPagesAndSkipsImages() throws Exception {
        var result = kordoc("""
                {"success":true,"fileType":"pdf","blocks":[{"type":"image","text":"image_001.png","pageNumber":1},
                 {"type":"paragraph","text":"정산 방법","pageNumber":2}],"metadata":{"modifiedAt":"2026-12-23T10:55:59"},
                 "warnings":[{"code":"OCR_APPLIED"}]}
                """);
        assertEquals(List.of(new Segment("정산 방법", "", "2쪽")), result.segments());
        assertEquals(OffsetDateTime.parse("2026-12-23T10:55:59+09:00"), result.datedAt());
    }

    @Test
    @DisplayName("깨진 파일과 글자 인식을 쓸 수 없는 경우를 다른 코드로 알린다")
    void separatesBrokenFilesFromUnavailableOcr() throws Exception {
        assertEquals("PARSE_FAILED", code(() -> kordoc("{\"success\":false,\"code\":\"ENCRYPTED\"}")));
        assertEquals("PARSE_FAILED", code(() -> kordoc("JSON 아님")));
        // kordoc은 OCR을 못 해도 성공으로 돌려준다
        assertEquals("OCR_UNAVAILABLE", code(() -> kordoc("""
                {"success":true,"fileType":"pdf","blocks":[],"warnings":[{"code":"OCR_FAILED"}]}
                """)));
        assertEquals("OCR_UNAVAILABLE", code(() -> kordoc("")));
        assertEquals("OCR_UNAVAILABLE", code(() -> new KordocParser("/없는/node", "cli.js", Duration.ofSeconds(1),
                new JsonMapper()).parse(dir, () -> { })));
    }

    @Test
    @DisplayName("글자 인식 모델이 없거나 받지 못한 그림은 다시 시도할 수 있게 알린다")
    void reportsMissingOcrModelAsUnavailable() throws Exception {
        assertEquals("OCR_UNAVAILABLE", code(() -> kordoc("""
                {"success":false,"fileType":"image","code":"PARSE_ERROR",
                 "error":"PP-OCRv5 mobile det 모델 받기 실패(huggingface.co 연결 실패 ENOTFOUND)"}
                """)));
        assertEquals("OCR_UNAVAILABLE", code(() -> kordoc("""
                {"success":false,"fileType":"image","code":"PARSE_ERROR","error":"모델 없음 (KORDOC_OFFLINE)"}
                """)));
        assertEquals("PARSE_FAILED", code(() -> kordoc("""
                {"success":false,"fileType":"image","code":"PARSE_ERROR","error":"그림을 열 수 없음"}
                """)));
    }

    @Test
    @DisplayName("변환이 너무 오래 걸리면 멈추고 임시 파일을 지운다")
    void stopsSlowConversionAndCleansTemporaryFiles() throws Exception {
        Path seen = dir.resolve("seen");
        String script = "echo secret > leftover.txt; echo \"$TMPDIR\" > '" + seen + "'; env > '" + dir.resolve("env")
                + "'; exec sleep 60";
        var checks = new AtomicInteger();
        assertEquals("PARSE_FAILED", code(() -> kordoc(script, "", Duration.ofSeconds(1), checks::incrementAndGet)));
        assertEquals(1, checks.get());
        assertFalse(Files.exists(Path.of(Files.readString(seen).strip())));
        for (String line : Files.readAllLines(dir.resolve("env")))
            assertFalse(line.startsWith("DB_") || line.contains("TOKEN"), line.split("=")[0]);
    }

    @Test
    @DisplayName("HTML에서 제목을 구분한다")
    void marksHtmlHeadings() throws Exception {
        Path file = Files.writeString(dir.resolve("a"), "<h1>교정 안내서</h1><p>순서를 지킨다.</p><h2>반환 절차</h2>");
        assertEquals(List.of(true, false, true),
                new HtmlParser().parse(file).segments().stream().map(Segment::heading).toList());
    }

    @Test
    @DisplayName("항목 이름이 왼쪽에 있는 표는 첫 줄을 제목으로 보지 않는다")
    void doesNotRepeatFirstRowWhenNamesAreOnTheLeft() throws Exception {
        Path file = Files.writeString(dir.resolve("a"), """
                <table><tr><th>보낸 사람</th><td>발신 담당</td></tr><tr><th>받는 사람</th><td>수신 담당</td></tr></table>""");
        var segments = new HtmlParser().parse(file).segments();
        assertEquals("받는 사람 | 수신 담당", segments.getLast().text());
        assertNull(segments.getLast().header());
    }

    @Test
    @DisplayName("HTML의 문단과 표를 순서대로 읽는다")
    void readsHtmlParagraphsAndTables() throws Exception {
        Path file = Files.writeString(dir.resolve("a"), """
                <html><head><title>정산</title><style>p{}</style><script>alert(1)</script></head><body>
                <div>머리말 <b>굵게</b><p>첫 문단</p>꼬리말</div>
                <table><tr><th>거래처</th><th>단가</th></tr><tr><td>한빛상사</td><td>1200</td></tr></table>
                </body></html>
                """);
        assertEquals(List.of("정산", "머리말 굵게", "첫 문단", "꼬리말", "거래처 | 단가", "한빛상사 | 1200"),
                new HtmlParser().parse(file).segments().stream().map(Segment::text).toList());
        Files.write(file, "<p>한글 문서</p>".getBytes(Charset.forName("MS949")));
        assertEquals("한글 문서", new HtmlParser().parse(file).segments().getFirst().text());
    }

    @Test
    @DisplayName("메일 본문은 한 번만 읽고 첨부 파일은 뺀다")
    void readsMailBodyOnceWithoutAttachments() throws Exception {
        Path file = Files.writeString(dir.resolve("a"), """
                From: =?UTF-8?B?6rmA7LKg7IiY?= <kim@example.com>
                To: lee@example.com
                Subject: =?UTF-8?B?64uo6rCAIOuzgOqyvQ==?=
                Date: Tue, 1 Dec 2026 09:00:00 +0900
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary=out

                --out
                Content-Type: multipart/alternative; boundary=in

                --in
                Content-Type: text/plain; charset=utf-8

                본문 하나

                본문 둘
                --in
                Content-Type: text/html; charset=utf-8

                <p>본문 하나</p>
                --in--
                --out
                Content-Type: text/plain; name=secret.txt
                Content-Disposition: attachment; filename=secret.txt

                첨부 내용
                --out--
                """);
        var mail = new EmlParser().parse(file);
        assertEquals(List.of("제목: 단가 변경", "보낸 사람: 김철수 <kim@example.com>", "받는 사람: lee@example.com",
                        "날짜: Tue, 1 Dec 2026 09:00:00 +0900", "본문 하나", "본문 둘"),
                mail.segments().stream().map(Segment::text).toList());
        assertEquals(OffsetDateTime.parse("2026-12-01T09:00:00+09:00"), mail.datedAt());
        Files.writeString(file, "메일이 아닌 글");
        assertEquals("PARSE_FAILED", code(() -> new EmlParser().parse(file)));
    }
}
