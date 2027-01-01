package com.nagalge.domain.document.service.file;

import java.util.Arrays;
import java.util.Optional;

/** 내려받을 수 있는 파일 형식. 확장자를 요청의 format 값으로도 쓴다 */
public enum DocumentFormat {

    PDF("pdf", "application/pdf"),
    WORD("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    EXCEL("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final String extension;
    private final String contentType;

    DocumentFormat(String extension, String contentType) {
        this.extension = extension;
        this.contentType = contentType;
    }

    public static Optional<DocumentFormat> find(String extension) {

        return Arrays.stream(values()).filter(format -> format.extension.equals(extension)).findFirst();
    }

    public String extension() {

        return extension;
    }

    public String contentType() {

        return contentType;
    }
}
