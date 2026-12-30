package com.nagalge.domain.material.service.storage;

import com.nagalge.domain.material.exception.MaterialProcessException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ByteArrayResource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 진짜 S3 대신, 메모리에 저장하는 작은 서버로 SDK가 보내는 요청까지 확인한다 */
class S3MaterialStorageTest {
    private static final String BUCKET = "test-bucket";

    private final Map<String, byte[]> objects = new ConcurrentSkipListMap<>();
    private HttpServer server;
    private S3Client s3Client;
    private S3MaterialStorage storage;
    private boolean broken;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();
        s3Client = S3Client.builder()
                .endpointOverride(URI.create("http://localhost:" + server.getAddress().getPort()))
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .forcePathStyle(true)
                // 가짜 서버가 본문을 그대로 읽을 수 있게 체크섬을 덧붙이지 않는다
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .build();
        storage = new S3MaterialStorage(s3Client, BUCKET);
    }

    @AfterEach
    void stopServer() {
        s3Client.close();
        server.stop(0);
    }

    @Test
    @DisplayName("저장한 원본을 임시 파일로 받아 읽고, 끝나면 임시 파일을 지운다")
    void readsSavedOriginalThroughTemporaryFile() {
        String path = save("1", "2", "정산 방법");
        var seen = new AtomicReference<Path>();

        String text = storage.read(path, file -> {
            seen.set(file);
            return readText(file);
        });

        assertTrue(path.startsWith("uploads/1/2/"));
        assertEquals("정산 방법", text);
        assertFalse(Files.exists(seen.get().getParent()));
    }

    @Test
    @DisplayName("읽다가 실패해도 임시 파일을 지운다")
    void deletesTemporaryFileWhenReaderFails() {
        String path = save("1", "2", "정산 방법");
        var seen = new AtomicReference<Path>();

        assertThrows(IllegalStateException.class, () -> storage.read(path, file -> {
            seen.set(file);
            throw new IllegalStateException();
        }));

        assertFalse(Files.exists(seen.get().getParent()));
    }

    @Test
    @DisplayName("S3에 원본이 없으면 저장소 오류로 알리고 다시 시도할 수 있게 한다")
    void reportsMissingOriginalAsRetryable() {
        var error = assertThrows(MaterialProcessException.class, () -> storage.read("1/2/none", file -> file));

        assertEquals("STORAGE_UNAVAILABLE", error.getCode());
        assertTrue(error.isRetryable());
    }

    @Test
    @DisplayName("원본 하나를 지우고, 지우지 못하면 false를 돌려준다")
    void deletesOneOriginal() {
        String path = save("1", "2", "정산 방법");

        broken = true;
        assertFalse(storage.delete(path));
        broken = false;
        assertTrue(storage.delete(path));

        assertTrue(objects.isEmpty());
    }

    @Test
    @DisplayName("건의 원본만 모두 지우고 번호가 비슷한 다른 건은 남긴다")
    void deletesOnlyOriginalsOfTheCase() {
        save("1", "2", "가");
        save("1", "2", "나");
        String other = save("1", "20", "다");

        storage.deleteCase("1", "2");

        assertEquals(Set.of(other), objects.keySet());
    }

    @Test
    @DisplayName("원본이 없는 건도 문제없이 지운다")
    void ignoresCaseWithoutOriginals() {
        assertDoesNotThrow(() -> storage.deleteCase("1", "2"));
    }

    @Test
    @DisplayName("일부 원본을 지우지 못하면 예외를 던진다")
    void failsWhenSomeOriginalsRemain() {
        save("1", "2", "locked");

        assertThrows(IllegalStateException.class, () -> storage.deleteCase("1", "2"));
    }

    @Test
    @DisplayName("버킷 이름이 없으면 서버를 켤 때 바로 알린다")
    void rejectsBlankBucket() {
        assertThrows(IllegalArgumentException.class, () -> new S3MaterialStorage(s3Client, ""));
    }

    private String save(String companyId, String handoverId, String text) {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);

        return storage.save(companyId, handoverId, new ByteArrayResource(content), content.length);
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- 가짜 S3 ----

    private void answer(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String key = exchange.getRequestURI().getPath().replaceFirst("^/" + BUCKET + "/?", "");
        if (broken) {
            send(exchange, 403, "<Error><Code>AccessDenied</Code></Error>");
            return;
        }
        switch (exchange.getRequestMethod()) {
            case "PUT" -> {
                objects.put(key, body);
                send(exchange, 200, "");
            }
            case "DELETE" -> {
                objects.remove(key);
                send(exchange, 204, "");
            }
            case "POST" -> send(exchange, 200, deleteAll(new String(body, StandardCharsets.UTF_8)));
            default -> answerGet(exchange, key);
        }
    }

    private void answerGet(HttpExchange exchange, String key) throws IOException {
        if (key.isEmpty()) {
            send(exchange, 200, list(exchange.getRequestURI().getRawQuery()));
            return;
        }
        byte[] content = objects.get(key);
        if (content == null) {
            send(exchange, 404, "<Error><Code>NoSuchKey</Code></Error>");
            return;
        }
        send(exchange, 200, new String(content, StandardCharsets.UTF_8));
    }

    private String list(String query) {
        var matcher = Pattern.compile("prefix=([^&]*)").matcher(query);
        String prefix = matcher.find() ? URLDecoder.decode(matcher.group(1), StandardCharsets.UTF_8) : "";
        String contents = objects.keySet().stream()
                .filter(key -> key.startsWith(prefix))
                .map(key -> "<Contents><Key>" + key + "</Key></Contents>")
                .collect(Collectors.joining());

        return "<ListBucketResult><IsTruncated>false</IsTruncated>" + contents + "</ListBucketResult>";
    }

    // 내용이 locked인 원본은 지우지 못한 것으로 답한다
    private String deleteAll(String request) {
        var errors = new StringBuilder();
        var matcher = Pattern.compile("<Key>([^<]+)</Key>").matcher(request);
        while (matcher.find()) {
            String key = matcher.group(1);
            if (new String(objects.get(key), StandardCharsets.UTF_8).equals("locked")) {
                errors.append("<Error><Key>").append(key).append("</Key><Code>AccessDenied</Code></Error>");
            } else {
                objects.remove(key);
            }
        }

        return "<DeleteResult>" + errors + "</DeleteResult>";
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }
}
