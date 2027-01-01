package com.nagalge.domain.document.controller;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentFile;
import com.nagalge.domain.document.service.DocumentDownloadService;
import com.nagalge.domain.document.service.DocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** API-039 최신 승인본 보기, API-040 인수인계서만 받기 */
@RestController
@RequestMapping("/api/v1/handovers/{handoverId}/document")
@Tag(name = "인수인계서와 패키지")
@RequiredArgsConstructor
public class DocumentController {

    private final DocumentService documentService;
    private final DocumentDownloadService documentDownloadService;

    /** API-039 최신 승인본 보기 (DOC-002) */
    @GetMapping
    @Operation(operationId = "getDocument", summary = "최신 승인본 보기")
    public Document get(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId) {

        return documentService.get(memberId, handoverId);
    }

    /** API-040 인수인계서만 받기 (DOC-002) */
    @GetMapping("/file")
    @Operation(operationId = "downloadDocument", summary = "인수인계서만 받기")
    public void download(
            @AuthenticationPrincipal String memberId,
            @PathVariable String handoverId,
            // 값이 없을 때도 지원하지 않는 형식으로 답하려고 필수 검사를 끈다
            @Parameter(required = true, description = "pdf, docx, xlsx")
            @RequestParam(required = false) String format,
            HttpServletResponse response) throws IOException {

        DocumentFile file = documentDownloadService.createFile(memberId, handoverId, format);

        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(file.fileName(), StandardCharsets.UTF_8)
                .build();
        response.setContentType(file.contentType());
        // 길이를 알려 둬야 중간에 끊긴 파일을 브라우저가 다 받은 것으로 보지 않는다
        response.setContentLength(file.bytes().length);
        // 중간에 멈추면 연결이 닫혀야 받는 쪽이 나머지를 계속 기다리지 않는다
        response.setHeader(HttpHeaders.CONNECTION, "close");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());
        // 다른 주소에서 온 화면(React)도 파일 이름을 읽을 수 있게 한다
        response.setHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, HttpHeaders.CONTENT_DISPOSITION);

        documentDownloadService.send(memberId, handoverId, file, response.getOutputStream());
    }
}
