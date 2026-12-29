package com.nagalge.domain.latestitem;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.document.service.DraftJobScheduler;
import com.nagalge.domain.document.service.DraftJobWorker;
import com.nagalge.domain.document.service.DraftResultService;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.service.DraftGraphJobWorker;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService;
import com.nagalge.domain.latestitem.service.LatestPickWorker;
import com.nagalge.domain.material.service.MaterialProcessWorker;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 가짜 모델로 띄운 FastAPI와 실제 통신하며 API-024부터 초안 저장까지 확인한다. */
@SpringBootTest(properties = {
        "nagalge.material.enabled=true", "nagalge.material.graph-extraction-enabled=true",
        "nagalge.latest.enabled=true", "nagalge.ai.draft-enabled=true",
        "nagalge.material.poll-interval=1d", "nagalge.latest.poll-interval=1d",
        "nagalge.graph.work-edit-poll-interval=1d"
})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
@EnabledIfEnvironmentVariable(named = "LATEST_FLOW_AI_URL", matches = ".+")
class LatestCollectionDraftIntegrationTest {
    @TempDir static Path originals;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired AccountService accountService;
    @Autowired CompanyRepository companyRepository;
    @Autowired MaterialProcessWorker materialProcessWorker;
    @Autowired LatestPickWorker latestPickWorker;
    @Autowired DraftGraphJobWorker draftGraphJobWorker;
    @Autowired DraftJobWorker draftJobWorker;
    @Autowired DraftResultService draftResultService;
    @Autowired GraphDraftUpdateService graphDraftUpdateService;
    @Autowired Driver driver;
    @MockitoBean DraftJobScheduler draftJobScheduler;

    private long companyId;
    private long handoverId;
    private long memberId;
    private Cookie writer;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("nagalge.ai.base-url", () -> System.getenv("LATEST_FLOW_AI_URL"));
        registry.add("nagalge.storage.dir", () -> originals.toString());
    }

    @BeforeEach
    void createHandover() throws Exception {
        Member.Company company = companyRepository.save(new Member.Company("수집과 초안 검증"));
        companyId = Long.parseLong(company.id());
        String email = UUID.randomUUID() + "@example.org";
        memberId = Long.parseLong(accountService.create(email, company, "test-only").id());
        jdbcTemplate.update("update members set is_supervisor = true where id = ?", memberId);
        handoverId = jdbcTemplate.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, direct_write_at)
                values (?, ?, 'drafting', 'collecting', now()) returning id
                """, Long.class, companyId, UUID.randomUUID());
        jdbcTemplate.update("""
                insert into handover_access (company_id, handover_id, member_id, role)
                values (?, ?, ?, 'supervisor')
                """, companyId, handoverId, memberId);
        jdbcTemplate.update("""
                insert into handover_questions
                    (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                values (?, ?, 1, '업무', 1, '단가', true)
                """, companyId, handoverId);
        writer = mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "test-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        assertNotNull(writer);
    }

    @AfterEach
    void cleanUp() {
        if (handoverId == 0) return;
        driver.executableQuery("MATCH (node {companyId: $companyId, handoverId: $handoverId}) DETACH DELETE node")
                .withParameters(Map.of("companyId", Long.toString(companyId), "handoverId", Long.toString(handoverId)))
                .execute();
        jdbcTemplate.update("delete from handovers where id = ?", handoverId);
    }

    @Test
    @DisplayName("자료 업로드와 수집 끝내기부터 최신본 확정과 초안 저장까지 이어진다")
    void savesDraftAfterCollectingAndConfirming() throws Exception {
        upload("old.html", "1,200원");
        upload("new.html", "1,500원");
        finishAndPick(2);
        assertEquals(0, countJobs("draft"));

        JsonNode item = latestItem();
        String itemId = item.path("id").asString();
        long graphJobId = confirm(item, "1,500원", UUID.randomUUID());
        assertEquals(0, countJobs("draft"));
        assertTrue(draftGraphJobWorker.runNext());
        assertEquals("succeeded", jobStatus(graphJobId));
        String sourceId = assertLatest(itemId, "1,500원", "new.html");
        assertEquals("1,200원", graphDraftUpdateService.findLatest(scope(), itemId)
                .orElseThrow().previous().getFirst().value());

        var run = draftJobWorker.runNext(Duration.ofMinutes(2)).orElseThrow();
        assertEquals(roundKey(graphJobId), run.job().roundKey());
        String payload = jdbcTemplate.queryForObject("select payload::text from jobs where id = ?",
                String.class, run.job().id());
        JsonNode draftInput = objectMapper.readTree(payload);
        assertEquals("1,500원", draftInput.at("/confirmedValues/0/value").asString());
        assertEquals(sourceId, draftInput.at("/confirmedValues/0/sourceChunkIds/0").asString());
        draftResultService.save(run);
        assertEquals("succeeded", jobStatus(run.job().id()));
        assertEquals(1, jdbcTemplate.queryForObject("select count(*) from work_items where handover_id = ?",
                Integer.class, handoverId));
    }

    private void upload(String fileName, String value) throws Exception {
        byte[] html = ("<meta charset='utf-8'><p>단가: " + value + "</p>").getBytes(StandardCharsets.UTF_8);
        mvc.perform(multipart(path() + "/materials").file(new MockMultipartFile("files", fileName, "text/html", html))
                        .cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.results[0].outcome").value("accepted"));
    }

    private void finishAndPick(int materialCount) throws Exception {
        mvc.perform(post(path() + "/collection/finish").cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isAccepted());
        for (int index = 0; index < materialCount; index++) assertTrue(materialProcessWorker.runNext());
        assertEquals("completed", jdbcTemplate.queryForObject(
                "select material_status from handovers where id = ?", String.class, handoverId));
        assertTrue(latestPickWorker.runNext());
        assertEquals(1, countJobs("latest_pick"));
    }

    private JsonNode latestItem() throws Exception {
        byte[] response = mvc.perform(get(path() + "/latest-items").cookie(writer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(response).at("/items/0");
    }

    private long confirm(JsonNode item, String selected, UUID key) throws Exception {
        String candidateId = item.path("candidates").valueStream()
                .filter(candidate -> selected.equals(candidate.path("value").asString()))
                .findFirst().orElseThrow().path("id").asString();
        var body = Map.of("selections", List.of(Map.of("latestItemId", item.path("id").asString(),
                "candidateId", candidateId)));
        byte[] response = mvc.perform(post(path() + "/latest-items/confirm").cookie(writer)
                        .header("Idempotency-Key", key).contentType("application/json")
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsByteArray();
        return Long.parseLong(objectMapper.readTree(response).path("jobId").asString());
    }

    private String assertLatest(String itemId, String value, String fileName) {
        var latest = graphDraftUpdateService.findLatest(scope(), itemId).orElseThrow().latest();
        assertEquals(value, latest.value());
        assertEquals(fileName, latest.sources().getFirst().fileName());
        return latest.sources().getFirst().chunkId();
    }

    private int countJobs(String kind) {
        return jdbcTemplate.queryForObject("select count(*) from jobs where handover_id = ? and kind = ?",
                Integer.class, handoverId, kind);
    }

    private String jobStatus(long jobId) {
        return jdbcTemplate.queryForObject("select status from jobs where id = ?", String.class, jobId);
    }

    private UUID roundKey(long jobId) {
        return jdbcTemplate.queryForObject("select round_key from jobs where id = ?", UUID.class, jobId);
    }

    private Scope scope() {
        return new Scope(Long.toString(companyId), Long.toString(handoverId));
    }

    private String path() {
        return "/api/v1/handovers/" + handoverId;
    }
}
