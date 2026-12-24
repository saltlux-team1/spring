package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.service.DraftAiClient.Question;
import com.nagalge.domain.document.service.DraftJobWorker.DraftInput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(webEnvironment = RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "DRAFT_SMOKE_AI_DIR", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DraftFullFlowVerificationTest {
    private static final int AI_PORT = unusedPort();

    @Autowired JdbcTemplate jdbc;
    @Autowired DraftJobRepository jobs;
    @Autowired ObjectMapper json;
    @LocalServerPort int springPort;
    @TempDir Path temp;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("nagalge.ai.base-url", () -> "http://127.0.0.1:" + AI_PORT);
        properties.add("nagalge.internal.backend-service-token", () -> "draft-smoke-outbound");
        properties.add("nagalge.internal.ai-service-token", () -> "draft-smoke-inbound");
        properties.add("nagalge.ai.draft-enabled", () -> "true");
        properties.add("nagalge.ai.draft-poll-interval", () -> "300ms");
    }

    @Test
    void scheduledWorkerReachesFastApiAndRealEvidenceSearchThenSavesDraft() throws Exception {
        // IAPI-012가 포함된 Spring 소스와 FastAPI 가상환경이 필요하다.
        Path aiDir = Path.of(System.getenv("DRAFT_SMOKE_AI_DIR"));
        Path log = temp.resolve("fastapi.log");
        Path python = aiDir.resolve(".venv/Scripts/python.exe");
        if (!Files.isRegularFile(python)) python = aiDir.resolve(".venv/bin/python");
        var command = new ProcessBuilder(python.toString(),
                "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", Integer.toString(AI_PORT));
        command.directory(aiDir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        command.environment().put("FAKE_AI", "true");
        command.environment().put("IAPI_012_SMOKE", "true");
        command.environment().put("APP_ENV", "local");
        command.environment().put("LOG_LEVEL", "INFO");
        command.environment().put("PYTHONIOENCODING", "utf-8");
        command.environment().put("LANGSMITH_TRACING", "false");
        command.environment().put("BACKEND_BASE_URL", "http://127.0.0.1:" + springPort);
        command.environment().put("BACKEND_SERVICE_TOKEN", "draft-smoke-outbound");
        command.environment().put("AI_SERVICE_TOKEN", "draft-smoke-inbound");
        Process ai = command.start();
        try {
            await(() -> healthy(AI_PORT) || !ai.isAlive(), Duration.ofSeconds(35));
            assertTrue(healthy(AI_PORT), () -> read(log));
            long company = jdbc.queryForObject("insert into companies (name, request_key) values (?, ?) returning id",
                    Long.class, "Draft smoke test", UUID.randomUUID());
            try {
                long handover = jdbc.queryForObject("""
                        insert into handovers (company_id, request_key, status, material_status)
                        values (?, ?, 'drafting', 'processed') returning id
                        """, Long.class, company, UUID.randomUUID());
                long question = jdbc.queryForObject("""
                        insert into handover_questions
                            (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                        values (?, ?, 1, '업무', 1, '회의 시간', true) returning id
                        """, Long.class, company, handover);
                UUID round = UUID.randomUUID();
                var input = new DraftInput(
                        List.of(new Question(Long.toString(question), "업무", "회의 시간", true)), List.of());
                assertTrue(jobs.enqueue(company, handover, round, json.valueToTree(input)));
                await(() -> !"waiting".equals(status(round)) && !"running".equals(status(round)),
                        Duration.ofSeconds(25));
                assertEquals("succeeded", status(round), () -> read(log));
                assertEquals(1, jdbc.queryForObject("""
                        select count(*) from work_items where handover_id = ? and question_id = ?
                            and draft_content = '' and content = '' and source_type is null
                        """, Integer.class, handover, question));
                String transcript = read(log);
                assertTrue(transcript.contains("candidates=0"), () -> transcript);
                assertTrue(transcript.contains("POST /internal/v1/drafts HTTP/1.1\" 200"), () -> transcript);
                transcript.lines().filter(line -> line.contains("candidates=0")
                        || line.contains("/internal/v1/evidence-searches")
                        || line.contains("POST /internal/v1/drafts")).forEach(System.out::println);
                System.out.println("HTTP IAPI-004 200; real Spring IAPI-012 candidates=0; one blank work item; job succeeded");
            } finally {
                jdbc.update("delete from handovers where company_id = ?", company);
                jdbc.update("delete from companies where id = ?", company);
            }
        } finally {
            ai.destroy();
            if (!ai.waitFor(5, TimeUnit.SECONDS)) ai.destroyForcibly();
        }
    }

    private String status(UUID round) {
        return jdbc.queryForObject("select status from jobs where round_key = ? and kind = 'draft'", String.class, round);
    }

    private static boolean healthy(int port) {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                    .timeout(Duration.ofSeconds(1)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException ex) {
            return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(200);
    }

    private static String read(Path log) {
        try { return new String(Files.readAllBytes(log), StandardCharsets.UTF_8); }
        catch (IOException ex) { return "FastAPI log unavailable"; }
    }

    private static int unusedPort() {
        try (var socket = new ServerSocket(0)) { return socket.getLocalPort(); }
        catch (IOException ex) { throw new IllegalStateException(ex); }
    }
}
