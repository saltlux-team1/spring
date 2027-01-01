package com.nagalge.domain.document.service.file;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentItem;
import com.nagalge.domain.document.dto.DocumentDto.DocumentSection;
import org.apache.poi.xwpf.usermodel.TableWidthType;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** 승인본을 Word로 만든다. 섹션마다 문항과 답을 표로 보여 준다 */
@Component
public class WordDocumentWriter implements DocumentFileWriter {

    private static final String FONT_NAME = "맑은 고딕";

    // Word의 길이 단위는 1/20pt다
    private static final int PAGE_WIDTH = 11906;     // A4
    private static final int PAGE_HEIGHT = 16838;
    private static final int PAGE_MARGIN = 1000;
    private static final int QUESTION_WIDTH = 2970;
    private static final int ANSWER_WIDTH = PAGE_WIDTH - PAGE_MARGIN * 2 - QUESTION_WIDTH;
    private static final int CELL_PADDING = 120;

    @Override
    public DocumentFormat format() {

        return DocumentFormat.WORD;
    }

    @Override
    public byte[] write(Document document) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (XWPFDocument word = new XWPFDocument()) {
            setPageSize(word);
            addText(word.createParagraph(), TITLE, 22, true, MAIN_COLOR);
            addText(word.createParagraph(), DocumentFileWriter.toSummary(document), 9, false, MUTED_COLOR);

            for (DocumentSection section : document.content().sections()) {
                addSectionName(word, section.name());
                if (!section.items().isEmpty()) addTable(word, section);
            }
            word.write(output);
        }

        return output.toByteArray();
    }

    private static void setPageSize(XWPFDocument word) {
        CTSectPr page = word.getDocument().getBody().addNewSectPr();

        CTPageSz size = page.addNewPgSz();
        size.setW(PAGE_WIDTH);
        size.setH(PAGE_HEIGHT);

        CTPageMar margin = page.addNewPgMar();
        margin.setTop(PAGE_MARGIN);
        margin.setBottom(PAGE_MARGIN);
        margin.setLeft(PAGE_MARGIN);
        margin.setRight(PAGE_MARGIN);
    }

    private static void addSectionName(XWPFDocument word, String name) {
        XWPFParagraph paragraph = word.createParagraph();
        paragraph.setSpacingBefore(360);
        paragraph.setSpacingAfter(100);
        paragraph.setKeepNext(true);    // 섹션 이름만 쪽 끝에 남지 않게 한다

        addText(paragraph, name, 14, true, MAIN_COLOR);
    }

    private static void addTable(XWPFDocument word, DocumentSection section) {
        XWPFTable table = word.createTable(section.items().size(), 2);
        table.setWidthType(TableWidthType.DXA);
        table.setWidth(QUESTION_WIDTH + ANSWER_WIDTH);
        table.setCellMargins(CELL_PADDING, CELL_PADDING, CELL_PADDING, CELL_PADDING);
        setBorders(table);

        for (int index = 0; index < section.items().size(); index++) {
            DocumentItem item = section.items().get(index);
            String answerColor = DocumentFileWriter.isEmpty(item) ? MUTED_COLOR : TEXT_COLOR;

            table.getRow(index).setCantSplitRow(true);    // 문항 하나가 두 쪽으로 나뉘지 않게 한다

            XWPFTableCell question = table.getRow(index).getCell(0);
            question.setColor(QUESTION_COLOR);
            fillCell(question, QUESTION_WIDTH, item.text(), true, TEXT_COLOR);

            XWPFTableCell answer = table.getRow(index).getCell(1);
            fillCell(answer, ANSWER_WIDTH, DocumentFileWriter.toAnswer(item), false, answerColor);
        }
    }

    private static void setBorders(XWPFTable table) {
        table.setTopBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
        table.setBottomBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
        table.setLeftBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
        table.setRightBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
        table.setInsideHBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
        table.setInsideVBorder(XWPFBorderType.SINGLE, 4, 0, LINE_COLOR);
    }

    private static void fillCell(XWPFTableCell cell, int width, String text, boolean bold, String color) {
        cell.setWidthType(TableWidthType.DXA);
        cell.setWidth(String.valueOf(width));

        XWPFParagraph paragraph = cell.getParagraphs().getFirst();
        paragraph.setSpacingBetween(1.25);
        addText(paragraph, text, 10, bold, color);
    }

    private static void addText(XWPFParagraph paragraph, String text, int size, boolean bold, String color) {
        XWPFRun run = paragraph.createRun();
        run.setFontFamily(FONT_NAME);
        run.setFontSize(size);
        run.setBold(bold);
        run.setColor(color);

        // Word는 글 안의 줄바꿈 문자를 무시하므로 줄마다 줄바꿈을 따로 넣는다
        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            if (index > 0) run.addBreak();
            run.setText(lines[index], index);
        }
    }
}
