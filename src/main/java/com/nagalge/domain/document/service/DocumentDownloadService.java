package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentFile;
import com.nagalge.domain.document.service.file.DocumentFileWriter;
import com.nagalge.domain.document.service.file.DocumentFormat;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

import static com.nagalge.global.exception.ErrorCode.*;

/** API-040 인수인계서만 받기 (DOC-002). 파일을 만들고 보내는 동안 DB 연결을 잡지 않게 트랜잭션을 걸지 않는다 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentDownloadService {

    private static final int CHUNK_SIZE = 64 * 1024;

    private final DocumentService documentService;
    private final List<DocumentFileWriter> documentFileWriters;

    /** 최신 승인본으로 파일을 만든다. 만드는 중에 새 버전이 나와도 처음 읽은 버전을 준다 */
    public DocumentFile createFile(String memberId, String handoverId, String formatName) {
        // 볼 수 없는 사람에게는 형식 오류보다 404를 먼저 준다
        Document document = documentService.getForDownload(memberId, handoverId);
        DocumentFormat format = DocumentFormat.find(formatName)
                .orElseThrow(() -> new BusinessException(UNSUPPORTED_DOWNLOAD_FORMAT));

        byte[] bytes = write(document, format);

        // 만드는 동안 종료됐으면 보내기 전에 막는다
        documentService.checkDownloadable(memberId, handoverId);

        String fileName = DocumentFileWriter.TITLE + "_v" + document.versionNo() + "." + format.extension();
        return new DocumentFile(fileName, format.contentType(), bytes);
    }

    /**
     * 파일을 나눠 보내면서 그 사이 건이 종료됐는지 확인한다.
     * 이미 보내기 시작해 오류 응답으로 바꿀 수 없으므로, 종료되면 나머지를 보내지 않고 false를 준다
     */
    public boolean send(String memberId, String handoverId, DocumentFile file, OutputStream output)
            throws IOException {
        byte[] bytes = file.bytes();

        for (int offset = 0; offset < bytes.length; offset += CHUNK_SIZE) {
            if (offset > 0 && !isStillDownloadable(memberId, handoverId)) return false;

            output.write(bytes, offset, Math.min(CHUNK_SIZE, bytes.length - offset));
            output.flush();
        }

        return true;
    }

    private byte[] write(Document document, DocumentFormat format) {
        DocumentFileWriter writer = documentFileWriters.stream()
                .filter(candidate -> candidate.format() == format)
                .findFirst()
                .orElseThrow();

        try {
            return writer.write(document);
        } catch (IOException | RuntimeException e) {
            // 예외 메시지에 문서 내용이 들어갈 수 있어 종류만 남긴다
            log.error("인수인계서 파일을 만들지 못함: 형식 {}, 원인 {}", format, e.getClass().getName());
            throw new BusinessException(FILE_GENERATION_FAILED);
        }
    }

    // 확인하지 못했을 때도 보내지 않는다
    private boolean isStillDownloadable(String memberId, String handoverId) {
        try {
            documentService.checkDownloadable(memberId, handoverId);

            return true;
        } catch (RuntimeException e) {
            log.info("인수인계서 전송을 중단함: 건 {}, 원인 {}", handoverId, e.getClass().getSimpleName());

            return false;
        }
    }
}
