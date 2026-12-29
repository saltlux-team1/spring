package com.nagalge.domain.knowledge;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.repository.ChunkRepository;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockingDetails;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
@EnabledIfEnvironmentVariable(named = "GRAPH_EXTRACTION_TEST_URL", matches = ".+")
class MaterialGraphUploadIntegrationTest {
    private static final String FILENAME = "정산안내.html";
    private static final String DOCUMENT = """
            <!doctype html>
            <meta charset="UTF-8">
            <h2>계약</h2>
            <p>단가: 1,200원</p>
            <h2>정산 조건</h2>
            <p>단가: 1,200원</p>
            <p>정산: 매월 말일</p>
            <p>연락처: 010-1234-5678</p>
            """;

    @TempDir static Path storage;

    @LocalServerPort int port;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;
    @Autowired ChunkRepository chunks;
    @Autowired GraphPersistenceService graph;
    @Autowired Driver neo4j;
    @MockitoBean MailSender mail;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("nagalge.ai.base-url", () -> System.getenv("GRAPH_EXTRACTION_TEST_URL"));
        registry.add("nagalge.material.enabled", () -> "true");
        registry.add("nagalge.material.graph-extraction-enabled", () -> "true");
        registry.add("nagalge.material.poll-interval", () -> "250ms");
        registry.add("nagalge.material.delete-originals", () -> "false");
        registry.add("nagalge.storage.dir", () -> storage.toString());
        registry.add("spring.neo4j.uri", () -> System.getenv("NEO4J_TEST_URI"));
        registry.add("spring.neo4j.authentication.username", () -> System.getenv("NEO4J_TEST_USERNAME"));
        registry.add("spring.neo4j.authentication.password", () -> System.getenv("NEO4J_TEST_PASSWORD"));
    }

    @Test
    void uploadsHtmlAndStoresAnswersWithPostgresChunkIdsInNeo4j() throws Exception {
        var http = RestClient.create("http://127.0.0.1:" + port + "/api/v1");
        String suffix = UUID.randomUUID().toString();
        var company = companies.save(new Member.Company("파일 업로드 테스트"));
        var admin = accounts.create("owner-" + suffix + "@example.org", company, "test");
        admin.grant("company_admin");
        admin.grant("supervisor");
        members.save(admin);
        String adminSession = session(http.post().uri("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", admin.email, "password", "test")));
        String writerEmail = "writer-" + suffix + "@example.org";
        var handover = http.post().uri("/handovers").header(HttpHeaders.COOKIE, adminSession)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "questions", List.of(question("단가"), question("정산"), question("담당자")),
                        "writer", Map.of("email", writerEmail, "role", "predecessor"),
                        "successor", Map.of("email", "successor-" + suffix + "@example.org")
                )).retrieve().toEntity(JsonNode.class);
        assertEquals(201, handover.getStatusCode().value());
        String handoverId = handover.getBody().at("/handover/id").asString();
        String path = "/handovers/" + handoverId;
        notifications.deliver();
        String invite = mockingDetails(mail).getInvocations().stream()
                .map(invocation -> (Notification.Mail) invocation.getArgument(0))
                .filter(message -> message.to().equals(writerEmail) && message.kind().equals("invitation"))
                .findFirst().orElseThrow().content().split("/invitations/")[1];
        String writerSession = session(http.post().uri("/invitations/{token}/signup", invite)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("password", "test", "passwordConfirm", "test")));

        var form = new LinkedMultiValueMap<String, Object>();
        form.add("files", new ByteArrayResource(DOCUMENT.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return FILENAME; }
        });
        var upload = http.post().uri(path + "/materials").header(HttpHeaders.COOKIE, writerSession)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form).retrieve().body(JsonNode.class);
        assertEquals("accepted", upload.at("/results/0/outcome").asString());
        String materialId = upload.at("/results/0/materialId").asString();
        long material = Long.parseLong(materialId);
        assertEquals(202, http.post().uri(path + "/collection/finish").header(HttpHeaders.COOKIE, writerSession)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .retrieve().toBodilessEntity().getStatusCode().value());

        awaitSucceeded(material);
        assertEquals(Boolean.TRUE, jdbc.queryForObject("""
                select (payload->>'graphExtracted')::boolean from jobs
                where kind = 'material_process' and target_id = ? and status = 'succeeded'
                """, Boolean.class, material));
        String companyId = company.id();
        var savedChunks = chunks.findForGraph(Long.parseLong(companyId), Long.parseLong(handoverId), material);
        assertEquals(2, savedChunks.size());
        assertFalse(savedChunks.stream().anyMatch(chunk -> chunk.content().contains("010-1234-5678")));
        assertEquals(2, jdbc.queryForObject(
                "select count(*) from chunks where material_id = ? and embedding is not null", Integer.class, material));
        try {
            var facts = graph.findDraft(new Scope(companyId, handoverId));
            assertEquals(2, facts.size());
            var cost = find(facts, "단가");
            var billing = find(facts, "정산");
            assertEquals("1,200원", cost.value());
            assertEquals("매월 말일", billing.value());
            assertEquals(List.of(source(savedChunks.get(0)), source(savedChunks.get(1))), cost.sources());
            assertEquals(List.of(source(savedChunks.get(1))), billing.sources());
            assertTrue(facts.stream().allMatch(fact -> materialId.equals(fact.materialId())));
        } finally {
            neo4j.executableQuery("""
                    MATCH (node {companyId: $companyId, handoverId: $handoverId}) DETACH DELETE node
                    """).withParameters(Map.of("companyId", companyId, "handoverId", handoverId)).execute();
        }
    }

    private static Map<String, Object> question(String name) {
        return Map.of("sectionName", "업무", "text", name, "required", true);
    }

    private static String session(RestClient.RequestBodySpec request) {
        String header = request.retrieve().toBodilessEntity().getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(header);
        return header.split(";", 2)[0];
    }

    private void awaitSucceeded(long material) throws InterruptedException {
        Instant limit = Instant.now().plus(Duration.ofSeconds(20));
        String status;
        do {
            status = jdbc.queryForObject("select concat_ws('/', status, failure_code) from handover_materials where id = ?",
                    String.class, material);
            if ("succeeded".equals(status)) return;
            if (status.startsWith("failed")) break;
            Thread.sleep(100);
        } while (Instant.now().isBefore(limit));
        fail("Expected the uploaded material to be processed, actual status " + status);
    }

    private static DraftFact find(List<DraftFact> facts, String item) {
        return facts.stream().filter(fact -> fact.item().equals(item)).findFirst().orElseThrow();
    }

    private static Source source(ChunkRepository.GraphChunk chunk) {
        return new Source(Long.toString(chunk.id()), FILENAME, chunk.location(), null, "material");
    }
}
