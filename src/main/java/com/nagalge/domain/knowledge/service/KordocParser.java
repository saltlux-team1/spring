package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.service.ExtractedText.Segment;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

// kordoc(tools/kordoc)을 명령으로 실행해 글자와 표를 뽑는다. 그림과 스캔 문서는 OCR로 읽는다
@Slf4j
@Component
public class KordocParser {
    // kordoc이 놓친 조문 제목. 예: 제3조 (좌석과 이용 시간)
    private static final Pattern ARTICLE = Pattern.compile("제 ?\\d+ ?조(의 ?\\d+)? ?\\(.{1,50}\\)");
    private static final int MAX_OUTPUT = 256 * 1024 * 1024;
    // DB 비밀번호 같은 값이 넘어가지 않게 필요한 환경변수만 넘긴다
    private static final Set<String> ENV = Set.of("PATH", "HOME", "LANG", "LC_ALL", "USERPROFILE", "SYSTEMROOT",
            "APPDATA", "LOCALAPPDATA", "KORDOC_MODEL_CACHE", "KORDOC_OFFLINE");

    private final String node;
    private final String cli;
    private final Duration timeout;
    private final ObjectMapper json;

    public KordocParser(@Value("${nagalge.kordoc.node:node}") String node,
                        @Value("${nagalge.kordoc.cli:tools/kordoc/node_modules/kordoc/dist/cli.js}") String cli,
                        @Value("${nagalge.kordoc.timeout:30m}") Duration timeout, ObjectMapper json) {
        this.node = node;
        this.cli = Path.of(cli).toAbsolutePath().toString();
        this.timeout = timeout;
        this.json = json;
    }

    ExtractedText parse(Path file, Runnable stillMine) {
        JsonNode result;
        try {
            result = json.readTree(run(file, stillMine));
        } catch (JacksonException e) {
            throw MaterialProcessException.parseFailed();
        }
        if (!result.path("success").asBoolean(false)) {
            String code = result.path("code").asString("");
            log.warn("kordoc 실패: code={}", code);
            // 글자 인식 모델이 없어서 못 읽은 그림은 PARSE_ERROR로 온다
            if (code.equals("MISSING_DEPENDENCY")
                    || code.equals("PARSE_ERROR") && result.path("error").asString("").contains("KORDOC_OFFLINE"))
                throw new MaterialProcessException(MaterialProcessException.OCR_UNAVAILABLE, true);
            throw MaterialProcessException.parseFailed();
        }
        checkWarnings(result.path("warnings"));
        return new ExtractedText(segments(result), datedAt(result.path("metadata")));
    }

    // OCR을 못 한 문서도 kordoc은 성공으로 돌려준다. 글자 없는 파일로 잘못 끝나지 않게 실패로 본다
    private static void checkWarnings(JsonNode warnings) {
        var codes = new TreeSet<String>();
        warnings.forEach(w -> codes.add(w.path("code").asString("")));
        if (codes.contains("OCR_FAILED") || codes.contains("NEEDS_OCR")) {
            log.warn("kordoc OCR 실패");
            throw new MaterialProcessException(MaterialProcessException.OCR_UNAVAILABLE, true);
        }
        codes.remove("OCR_APPLIED");
        if (!codes.isEmpty()) log.info("kordoc 경고: {}", codes);
    }

    // ---- 실행 ----

    private byte[] run(Path file, Runnable stillMine) {
        Path work = null;
        Process process = null;
        try {
            // 변환 중에 생기는 임시 파일은 이 폴더에 모아 끝나면 지운다
            work = Files.createTempDirectory("nagalge-kordoc");
            var builder = new ProcessBuilder(node, cli, file.toAbsolutePath().toString(),
                    "--format", "json", "--no-images", "--ocr-mode", "on");
            builder.directory(work.toFile());
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = builder.environment();
            env.keySet().removeIf(name -> !ENV.contains(name.toUpperCase(Locale.ROOT)));
            for (String name : List.of("TMPDIR", "TMP", "TEMP")) env.put(name, work.toString());
            try {
                process = builder.start();
            } catch (IOException e) {
                log.error("kordoc을 실행하지 못했어요. Node.js 설치와 NODE_COMMAND를 확인해 주세요.");
                throw new MaterialProcessException(MaterialProcessException.OCR_UNAVAILABLE, true);
            }
            return await(process, stillMine);
        } catch (IOException e) {
            throw new MaterialProcessException(MaterialProcessException.STORAGE_UNAVAILABLE, true);
        } finally {
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (work != null) deleteWork(work);
        }
    }

    private byte[] await(Process process, Runnable stillMine) throws IOException {
        // 결과에는 가리기 전 글이 들어 있어 파일로 받지 않고 메모리로만 읽는다
        var output = new FutureTask<>(() -> {
            try (var in = process.getInputStream()) {
                return in.readNBytes(MAX_OUTPUT + 1);
            }
        });
        Thread.ofVirtual().start(output);
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                try {
                    byte[] bytes = output.get(5, TimeUnit.SECONDS);
                    if (bytes.length > MAX_OUTPUT) throw MaterialProcessException.parseFailed();
                    if (bytes.length == 0) {
                        // 결과를 하나도 내지 못했다: 설치가 안 됐거나 메모리가 모자라 꺼졌다
                        log.error("kordoc이 결과를 내지 못했어요. tools/kordoc에서 npm ci를 했는지 확인해 주세요.");
                        throw new MaterialProcessException(MaterialProcessException.OCR_UNAVAILABLE, true);
                    }
                    return bytes;
                } catch (TimeoutException e) {
                    stillMine.run();
                    if (System.nanoTime() > deadline) {
                        log.warn("kordoc 시간 초과");
                        throw MaterialProcessException.parseFailed();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (ExecutionException e) {
            throw MaterialProcessException.parseFailed();
        }
    }

    private static void deleteWork(Path work) {
        try {
            FileSystemUtils.deleteRecursively(work);
        } catch (IOException e) {
            log.warn("kordoc 임시 폴더를 지우지 못했어요: {}", work);
        }
    }

    // ---- 결과 읽기 ----

    private static List<Segment> segments(JsonNode result) {
        String type = result.path("fileType").asString("");
        boolean realPages = !result.path("metadata").path("pageMode").asString("").equals("section");
        var out = new ArrayList<Segment>();
        int no = 0, sheet = 0;
        String sheetName = "";
        Segment sheetTitle = null;
        for (JsonNode block : result.path("blocks")) {
            no++;
            int page = block.path("pageNumber").asInt(0);
            if (type.equals("xlsx")) {
                // 시트마다 첫 블록이 시트 이름이다. 빈 시트의 이름은 넣지 않는다
                if (page != sheet) {
                    sheet = page;
                    sheetName = ExtractedText.clean(block.path("text").asString(""));
                    sheetTitle = new Segment(sheetName, area(sheetName), "제목");
                    if (block.path("type").asString("").equals("heading")) continue;
                }
                int before = out.size();
                add(out, block, area(sheetName), "", type);
                if (out.size() > before && sheetTitle != null) {
                    if (!sheetTitle.text().isEmpty()) out.add(before, sheetTitle);
                    sheetTitle = null;
                }
                continue;
            }
            String spot = switch (type) {
                case "image" -> "이미지";
                case "pptx" -> "슬라이드 " + page;
                default -> page == 0 ? "문단 " + no : realPages ? page + "쪽" : page + "구역";
            };
            add(out, block, "", spot, type);
        }
        return out;
    }

    private static String area(String sheetName) {
        return "시트 '" + sheetName + "' ";
    }

    private static void add(List<Segment> out, JsonNode block, String area, String spot, String type) {
        switch (block.path("type").asString("")) {
            case "image", "separator" -> { }
            case "table" -> addTable(out, block.path("table"), area, spot);
            case "heading" -> addText(out, block.path("text").asString(""), area, spot, type, true);
            default -> addText(out, block.path("text").asString(""), area, spot, type, false);
        }
        block.path("children").forEach(child -> add(out, child, area, spot, type));
        addText(out, block.path("footnoteText").asString(""), area, spot, type, false);
    }

    private static void addText(List<Segment> out, String raw, String area, String spot, String type,
                                boolean heading) {
        // hwpx는 원문의 $를 \$로 준다
        String text = ExtractedText.clean(type.equals("hwpx") ? raw.replace("\\$", "$") : raw);
        if (text.isEmpty()) return;
        boolean title = heading || ARTICLE.matcher(text).matches();
        out.add(new Segment(text, null, area, spot.isEmpty() ? "글상자" : spot, title));
    }

    private static void addTable(List<Segment> out, JsonNode table, String area, String spot) {
        String caption = ExtractedText.clean(table.path("caption").asString(""));
        if (!caption.isEmpty()) out.add(new Segment(caption, area, spot.isEmpty() ? "표 제목" : spot));

        List<List<String>> rows = cells(table.path("cells"));
        JsonNode sourceRows = table.path("sourceRows"), sourceCols = table.path("sourceCols");
        String header = null;
        for (int r = 0; r < rows.size(); r++) {
            String text = ExtractedText.row(rows.get(r));
            if (text.isBlank()) continue;
            String where = spot;
            if (spot.isEmpty()) {
                int row = sourceRows.path(r).asInt(r) + 1;
                int last = Math.max(0, rows.get(r).size() - 1);
                where = column(sourceCols.path(0).asInt(0)) + row + ":"
                        + column(sourceCols.path(last).asInt(last)) + row;
            }
            out.add(new Segment(text, header, area, where));
            if (header == null) header = text;
            else if (r == 1 && hasMergedCell(table.path("cells").path(0))) header =
                    join(rows.get(0), rows.get(1));
        }
    }

    // 가로로 합친 칸이 있는지
    private static boolean hasMergedCell(JsonNode row) {
        for (JsonNode cell : row) {
            if (cell.path("colSpan").asInt(1) > 1) return true;
        }
        return false;
    }

    // 제목 두 줄을 칸마다 이어 한 줄로 만든다
    private static String join(List<String> first, List<String> second) {
        var cells = new ArrayList<String>();
        for (int c = 0; c < second.size(); c++) {
            String above = c < first.size() ? first.get(c) : "";
            String below = second.get(c);
            if (above.equals(below)) cells.add(below);
            else cells.add((above + " " + below).strip());
        }
        return ExtractedText.row(cells);
    }

    // 세로로 합친 칸은 아래 줄에도 같은 글을 넣어 줄마다 뜻이 통하게 한다
    private static List<List<String>> cells(JsonNode table) {
        var rows = new ArrayList<List<String>>();
        for (JsonNode row : table) {
            var cells = new ArrayList<String>();
            for (JsonNode cell : row) cells.add(ExtractedText.cell(cell.path("text").asString("")));
            rows.add(cells);
        }
        for (int r = 0; r < rows.size(); r++) {
            for (int c = 0; c < rows.get(r).size(); c++) {
                int span = Math.min(rows.size() - r, table.path(r).path(c).path("rowSpan").asInt(1));
                for (int down = r + 1; down < r + span; down++) {
                    if (c < rows.get(down).size() && rows.get(down).get(c).isEmpty())
                        rows.get(down).set(c, rows.get(r).get(c));
                }
            }
        }
        return rows;
    }

    // 0, 25, 26 → A, Z, AA
    static String column(int index) {
        var name = new StringBuilder();
        for (int i = index; i >= 0; i = i / 26 - 1) name.insert(0, (char) ('A' + i % 26));
        return name.toString();
    }

    // 파일에 적힌 마지막 수정일, 없으면 만든 날. 시간대가 없으면 한국 시각으로 본다
    private static OffsetDateTime datedAt(JsonNode metadata) {
        for (String field : List.of("modifiedAt", "createdAt")) {
            String value = metadata.path(field).asString("");
            try {
                return OffsetDateTime.parse(value);
            } catch (DateTimeParseException e) {
                try {
                    return LocalDateTime.parse(value).atOffset(ZoneOffset.ofHours(9));
                } catch (DateTimeParseException ignored) {
                    // 다음 칸을 본다
                }
            }
        }
        return null;
    }
}
