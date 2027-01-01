package com.nagalge.domain.document.service.file;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentItem;

import java.io.IOException;
import java.time.format.DateTimeFormatter;

/** 승인본을 한 가지 형식의 파일로 만든다 */
public interface DocumentFileWriter {

    String TITLE = "인수인계서";
    String EMPTY_ANSWER = "(작성하지 않음)";

    // 세 형식이 함께 쓰는 색 (RGB)
    String MAIN_COLOR = "1F3A68";        // 제목
    String SECTION_COLOR = "DCE6F5";     // 섹션 배경
    String QUESTION_COLOR = "F5F7FA";    // 문항 배경
    String LINE_COLOR = "C9D1DC";        // 표 선
    String TEXT_COLOR = "000000";
    String WHITE = "FFFFFF";
    String MUTED_COLOR = "7A8594";       // 버전 정보, 비워 둔 답

    DocumentFormat format();

    byte[] write(Document document) throws IOException;

    // 제목 아래에 적는 버전과 최초 승인일
    static String toSummary(Document document) {
        String approvedDate = document.firstApprovedAt().format(DateTimeFormatter.ISO_LOCAL_DATE);

        return "버전 " + document.versionNo() + " · 최초 승인일 " + approvedDate;
    }

    // 비워 둔 선택 문항은 빠진 것으로 보이지 않게 표시한다
    static String toAnswer(DocumentItem item) {
        if (isEmpty(item)) return EMPTY_ANSWER;

        return item.content().replace("\r\n", "\n").replace('\r', '\n');
    }

    static boolean isEmpty(DocumentItem item) {

        return item.content() == null || item.content().isBlank();
    }
}
