package com.nagalge.domain.document.service.file;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentItem;
import com.nagalge.domain.document.dto.DocumentDto.DocumentSection;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HexFormat;

/** 승인본을 Excel로 만든다. 문항 하나가 한 줄이다 */
@Component
public class ExcelDocumentWriter implements DocumentFileWriter {

    private static final String FONT_NAME = "맑은 고딕";
    private static final int HEADER_ROW = 2;

    // 너비 자동 맞춤은 서버에 설치된 글꼴이 필요해서 글자 수로 정한다. 섹션, 문항, 내용 순서
    private static final int[] COLUMN_WIDTHS = {20, 35, 80};
    private static final float LINE_HEIGHT = 16;
    private static final float ROW_PADDING = 8;
    private static final float MAX_ROW_HEIGHT = 409;    // Excel이 허용하는 줄 높이의 한계

    @Override
    public DocumentFormat format() {

        return DocumentFormat.EXCEL;
    }

    @Override
    public byte[] write(Document document) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(TITLE);
            setLayout(sheet);

            addRow(sheet, 0, 30, createStyle(workbook, 18, true, MAIN_COLOR)).getCell(0).setCellValue(TITLE);
            addRow(sheet, 1, 20, createStyle(workbook, 9, false, MUTED_COLOR)).getCell(0)
                    .setCellValue(DocumentFileWriter.toSummary(document));
            addHeader(workbook, sheet);
            addSections(workbook, sheet, document);

            workbook.write(output);
        }

        return output.toByteArray();
    }

    private static void setLayout(XSSFSheet sheet) {
        for (int column = 0; column < COLUMN_WIDTHS.length; column++) {
            sheet.setColumnWidth(column, COLUMN_WIDTHS[column] * 256);    // 글자 하나가 256
        }
        sheet.setDisplayGridlines(false);
        sheet.createFreezePane(0, HEADER_ROW + 1);    // 아래로 내려도 제목 줄이 보이게 한다

        // 인쇄하면 세 컬럼이 한 쪽 너비에 들어가게 한다
        sheet.setFitToPage(true);
        sheet.getPrintSetup().setFitHeight((short) 0);
        sheet.getPrintSetup().setLandscape(true);
    }

    private static void addHeader(XSSFWorkbook workbook, XSSFSheet sheet) {
        XSSFCellStyle style = createTableStyle(workbook, true, WHITE, MAIN_COLOR);
        XSSFRow row = addRow(sheet, HEADER_ROW, 24, style);

        row.getCell(0).setCellValue("섹션");
        row.getCell(1).setCellValue("문항");
        row.getCell(2).setCellValue("내용");
    }

    private static void addSections(XSSFWorkbook workbook, XSSFSheet sheet, Document document) {
        XSSFCellStyle sectionStyle = createTableStyle(workbook, true, MAIN_COLOR, SECTION_COLOR);
        XSSFCellStyle questionStyle = createTableStyle(workbook, true, TEXT_COLOR, QUESTION_COLOR);
        XSSFCellStyle answerStyle = createTableStyle(workbook, false, TEXT_COLOR, WHITE);
        XSSFCellStyle emptyStyle = createTableStyle(workbook, false, MUTED_COLOR, WHITE);
        int rowIndex = HEADER_ROW + 1;

        for (DocumentSection section : document.content().sections()) {
            int firstRow = rowIndex;

            for (DocumentItem item : section.items()) {
                XSSFRow row = sheet.createRow(rowIndex++);
                row.setHeightInPoints(calculateHeight(item));
                XSSFCellStyle contentStyle = DocumentFileWriter.isEmpty(item) ? emptyStyle : answerStyle;

                addCell(row, 0, section.name(), sectionStyle);
                addCell(row, 1, item.text(), questionStyle);
                addCell(row, 2, DocumentFileWriter.toAnswer(item), contentStyle);
            }

            // 같은 섹션은 이름을 한 번만 보여 준다
            if (rowIndex - firstRow > 1) {
                sheet.addMergedRegion(new CellRangeAddress(firstRow, rowIndex - 1, 0, 0));
            }
        }
    }

    // 높이를 비워 두면 프로그램에 따라 여러 줄짜리 답이 겹쳐 보여서, 글 길이로 높이를 어림한다
    private static float calculateHeight(DocumentItem item) {
        int questionLines = countLines(item.text(), COLUMN_WIDTHS[1]);
        int answerLines = countLines(DocumentFileWriter.toAnswer(item), COLUMN_WIDTHS[2]);
        float height = Math.max(questionLines, answerLines) * LINE_HEIGHT + ROW_PADDING;

        return Math.min(height, MAX_ROW_HEIGHT);
    }

    private static int countLines(String text, int columnWidth) {
        int capacity = columnWidth - 4;    // 여백과 낱말 단위 줄바꿈으로 남는 자리
        int lines = 0;

        for (String line : text.split("\n", -1)) {
            // 한글은 영문과 숫자보다 두 배 넓다
            int width = line.codePoints().map(letter -> letter < 128 ? 1 : 2).sum();
            lines += Math.max(1, Math.ceilDiv(width, capacity));
        }

        return lines;
    }

    private static XSSFRow addRow(XSSFSheet sheet, int rowIndex, float height, XSSFCellStyle style) {
        XSSFRow row = sheet.createRow(rowIndex);
        row.setHeightInPoints(height);
        for (int column = 0; column < COLUMN_WIDTHS.length; column++) {
            row.createCell(column).setCellStyle(style);
        }

        return row;
    }

    // 글자로 저장하므로 '='로 시작하는 답도 수식으로 실행되지 않는다
    private static void addCell(XSSFRow row, int column, String value, XSSFCellStyle style) {
        XSSFCell cell = row.createCell(column);
        cell.setCellValue(value);
        cell.setCellStyle(style);
    }

    private static XSSFCellStyle createTableStyle(
            XSSFWorkbook workbook, boolean bold, String textColor, String backgroundColor) {
        XSSFCellStyle style = createStyle(workbook, 10, bold, textColor);
        style.setWrapText(true);
        style.setVerticalAlignment(VerticalAlignment.TOP);    // 높이 한계를 넘는 긴 답도 앞부분은 보이게 한다
        style.setFillForegroundColor(toColor(backgroundColor));
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);

        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setTopBorderColor(toColor(LINE_COLOR));
        style.setBottomBorderColor(toColor(LINE_COLOR));
        style.setLeftBorderColor(toColor(LINE_COLOR));
        style.setRightBorderColor(toColor(LINE_COLOR));

        return style;
    }

    private static XSSFCellStyle createStyle(XSSFWorkbook workbook, int size, boolean bold, String textColor) {
        XSSFFont font = workbook.createFont();
        font.setFontName(FONT_NAME);
        font.setFontHeightInPoints((short) size);
        font.setBold(bold);
        font.setColor(toColor(textColor));

        XSSFCellStyle style = workbook.createCellStyle();
        style.setFont(font);
        style.setVerticalAlignment(VerticalAlignment.CENTER);

        return style;
    }

    private static XSSFColor toColor(String rgb) {

        return new XSSFColor(HexFormat.of().parseHex(rgb));
    }
}
