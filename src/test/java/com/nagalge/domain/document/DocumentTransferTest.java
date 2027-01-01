package com.nagalge.domain.document;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.nagalge.domain.document.controller.DocumentController;
import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentContent;
import com.nagalge.domain.document.service.DocumentDownloadService;
import com.nagalge.domain.document.service.DocumentService;
import com.nagalge.domain.document.service.file.DocumentFileWriter;
import com.nagalge.domain.document.service.file.DocumentFormat;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Random;

/* API-040 전송 중단. 연결이 정말 끊기는지 보려고 실제 Tomcat으로 받는다. DB와 로그인은 쓰지 않는다 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = DocumentTransferTest.TestApplication.class)
class DocumentTransferTest {

    private static final int FILE_SIZE = 1_000_000;

    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class})
    @Import({DocumentController.class, DocumentDownloadService.class, GlobalExceptionHandler.class})
    static class TestApplication {}

    @Autowired DocumentDownloadService documentDownloadService;
    @MockitoBean DocumentService documentService;
    @MockitoBean DocumentFileWriter documentFileWriter;
    @LocalServerPort int port;

    private byte[] file;

    @BeforeEach
    void setup() throws Exception {
        file = new byte[FILE_SIZE];
        new Random(1).nextBytes(file);

        Document document = new Document(
                1, OffsetDateTime.now(), false, null, new DocumentContent(List.of(), List.of()));
        when(documentService.getForDownload(any(), anyString())).thenReturn(document);
        when(documentFileWriter.format()).thenReturn(DocumentFormat.PDF);
        when(documentFileWriter.write(any())).thenReturn(file);
    }

    @Test
    @Timeout(20)
    @DisplayName("종료되지 않으면 끝까지 받고, 나눠 보내는 동안 계속 확인한다")
    void sendsWholeFile() throws Exception {
        HttpResponse<byte[]> response = download();

        assertEquals(200, response.statusCode());
        assertArrayEquals(file, response.body());
        // 만든 직후 한 번, 그 뒤 64KB마다 한 번
        verify(documentService, times(16)).checkDownloadable(any(), anyString());
    }

    @Test
    @Timeout(20)
    @DisplayName("보내는 중에 종료되면 연결을 끊어 받는 쪽이 실패로 안다")
    void stopsWhenClosed() {
        doNothing().doNothing().doThrow(new BusinessException(ErrorCode.NOT_FOUND))
                .when(documentService).checkDownloadable(any(), anyString());

        assertThrows(IOException.class, this::download);
        verify(documentService, times(3)).checkDownloadable(any(), anyString());
    }

    @Test
    @Timeout(20)
    @DisplayName("파일을 만드는 동안 종료되면 파일 대신 404를 준다")
    void rejectsWhenClosedBeforeSending() throws Exception {
        doThrow(new BusinessException(ErrorCode.NOT_FOUND))
                .when(documentService).checkDownloadable(any(), anyString());

        assertEquals(404, download().statusCode());
    }

    private HttpResponse<byte[]> download() throws IOException, InterruptedException {
        URI uri = URI.create("http://localhost:" + port + "/api/v1/handovers/1/document/file?format=pdf");

        try (HttpClient client = HttpClient.newHttpClient()) {

            return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }
}
