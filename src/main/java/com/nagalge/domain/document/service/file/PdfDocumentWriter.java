package com.nagalge.domain.document.service.file;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentItem;
import com.nagalge.domain.document.dto.DocumentDto.DocumentSection;
import org.openpdf.text.Chunk;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.HeaderFooter;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.BaseFont;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.Normalizer;

/** 승인본을 PDF로 만든다. 서버에 한글 글꼴이 없어도 되게 글꼴을 파일에 넣는다 */
@Component
public class PdfDocumentWriter implements DocumentFileWriter {

    private static final String REGULAR_FONT = "GothicA1-Regular.ttf";
    private static final String BOLD_FONT = "GothicA1-Bold.ttf";
    private static final float MARGIN = 48;
    private static final float[] COLUMN_RATIOS = {3, 7};    // 문항, 답
    private static final char MISSING_LETTER = '□';

    private final byte[] regularFontBytes;
    private final byte[] boldFontBytes;

    public PdfDocumentWriter() throws IOException {
        regularFontBytes = new ClassPathResource("fonts/" + REGULAR_FONT).getContentAsByteArray();
        boldFontBytes = new ClassPathResource("fonts/" + BOLD_FONT).getContentAsByteArray();
    }

    @Override
    public DocumentFormat format() {

        return DocumentFormat.PDF;
    }

    @Override
    public byte[] write(Document document) throws IOException {
        // 글꼴 객체는 여러 요청이 함께 쓰기에 안전하지 않아 파일마다 새로 만든다
        BaseFont regular = createFont(REGULAR_FONT, regularFontBytes);
        BaseFont bold = createFont(BOLD_FONT, boldFontBytes);
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try (org.openpdf.text.Document pdf =
                     new org.openpdf.text.Document(PageSize.A4, MARGIN, MARGIN, MARGIN, MARGIN)) {
            PdfWriter.getInstance(pdf, output);
            pdf.setFooter(createPageNumber(regular));
            pdf.open();

            pdf.add(new Paragraph(30, TITLE, createStyle(bold, 22, MAIN_COLOR)));
            pdf.add(new Paragraph(18, DocumentFileWriter.toSummary(document), createStyle(regular, 9.5f, MUTED_COLOR)));

            for (DocumentSection section : document.content().sections()) {
                pdf.add(toTable(section, regular, bold));
            }
        }

        return output.toByteArray();
    }

    // 섹션 하나가 표 하나. 첫 줄은 섹션 이름, 그 아래는 문항과 답
    private static PdfPTable toTable(DocumentSection section, BaseFont regular, BaseFont bold) {
        PdfPTable table = new PdfPTable(COLUMN_RATIOS);
        table.setWidthPercentage(100);
        table.setSpacingBefore(18);
        table.setHeaderRows(1);        // 표가 다음 쪽으로 넘어가면 섹션 이름을 다시 보여 준다
        table.setSplitLate(false);     // 긴 답은 쪽 끝에서 나눠 빈 자리가 크게 남지 않게 한다

        PdfPCell name = createCell(section.name(), createStyle(bold, 12.5f, MAIN_COLOR), SECTION_COLOR);
        name.setColspan(COLUMN_RATIOS.length);
        table.addCell(name);

        for (DocumentItem item : section.items()) {
            Font answerStyle = createStyle(regular, 10, DocumentFileWriter.isEmpty(item) ? MUTED_COLOR : TEXT_COLOR);

            table.addCell(createCell(item.text(), createStyle(bold, 10, TEXT_COLOR), QUESTION_COLOR));
            table.addCell(createCell(DocumentFileWriter.toAnswer(item), answerStyle, WHITE));
        }

        return table;
    }

    private static PdfPCell createCell(String text, Font font, String backgroundColor) {
        Chunk chunk = new Chunk(toPrintable(text, font.getBaseFont()), font);
        // 기본값은 한글을 글자마다 끊으므로 띄어쓰기에서만 줄을 바꾼다. 한 줄보다 긴 낱말은 그래도 나뉜다
        chunk.setSplitCharacter((start, current, end, letters, chunks) -> letters[current] <= ' ');

        PdfPCell cell = new PdfPCell(new Phrase(chunk));
        cell.setLeading(0, 1.5f);
        cell.setPaddingTop(5);
        cell.setPaddingBottom(9);
        cell.setPaddingLeft(9);
        cell.setPaddingRight(9);
        cell.setBorderColor(toColor(LINE_COLOR));
        cell.setBorderWidth(0.7f);
        cell.setBackgroundColor(toColor(backgroundColor));

        return cell;
    }

    private static HeaderFooter createPageNumber(BaseFont baseFont) {
        HeaderFooter footer = new HeaderFooter(new Phrase("", createStyle(baseFont, 9, MUTED_COLOR)), true);
        footer.setAlignment(Element.ALIGN_CENTER);
        footer.setBorder(Rectangle.NO_BORDER);

        return footer;
    }

    private static BaseFont createFont(String name, byte[] bytes) throws IOException {

        return BaseFont.createFont(name, BaseFont.IDENTITY_H, BaseFont.EMBEDDED, BaseFont.NOT_CACHED, bytes, null);
    }

    private static Font createStyle(BaseFont baseFont, float size, String color) {

        return new Font(baseFont, size, Font.NORMAL, toColor(color));
    }

    private static Color toColor(String rgb) {

        return new Color(Integer.parseInt(rgb, 16));
    }

    // 글꼴에 없는 글자(한자, 이모지)는 PDF에서 말없이 사라지므로 □로 바꿔 빠진 것을 알 수 있게 한다
    private static String toPrintable(String text, BaseFont baseFont) {
        // 맥에서 붙여 넣은 글은 자음과 모음이 나뉘어 있을 수 있어 한 글자로 합친다
        String composed = Normalizer.normalize(text, Normalizer.Form.NFC).replace("\t", "    ");
        StringBuilder printable = new StringBuilder(composed.length());

        composed.codePoints().filter(letter -> !isInvisible(letter)).forEach(letter -> {
            boolean supported = letter == '\n' || baseFont.charExists(letter);
            printable.appendCodePoint(supported ? letter : MISSING_LETTER);
        });

        return printable.toString();
    }

    // 이모지를 잇거나 모양을 고르는, 눈에 보이지 않는 글자
    private static boolean isInvisible(int letter) {
        int type = Character.getType(letter);

        return letter != '\n' && (type == Character.FORMAT || type == Character.CONTROL
                || letter >= 0xFE00 && letter <= 0xFE0F);
    }
}
