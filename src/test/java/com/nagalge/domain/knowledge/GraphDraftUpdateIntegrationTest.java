package com.nagalge.domain.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Citation;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Item;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.GraphApprovalService;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.ApplyResult;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.AuthorSource;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.LatestConfirmation;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.WorkEdit;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
class GraphDraftUpdateIntegrationTest {

    private static final String QUESTION = "801";
    private static final String LATEST_ITEM = "401";
    private static Driver driver;
    private static GraphPersistenceService drafts;
    private static GraphDraftUpdateService updates;
    private static GraphApprovalService approved;

    private Scope scope;
    private Scope otherHandover;
    private Scope otherCompany;
    private String oldFact;
    private String newFact;

    @BeforeAll
    static void connect() throws IOException {
        driver = GraphDatabase.driver(System.getenv("NEO4J_TEST_URI"), AuthTokens.basic(
                Objects.requireNonNull(System.getenv("NEO4J_TEST_USERNAME")),
                Objects.requireNonNull(System.getenv("NEO4J_TEST_PASSWORD"))
        ));
        for (String statement : Files.readString(Path.of("neo4j", "constraints.cypher")).split(";")) {
            if (!statement.isBlank()) {
                driver.executableQuery(statement.strip()).execute();
            }
        }
        var json = JsonMapper.builder().build();
        drafts = new GraphPersistenceService(driver, json);
        updates = new GraphDraftUpdateService(driver);
        approved = new GraphApprovalService(driver, json);
    }

    @AfterAll
    static void disconnect() {
        if (driver != null) {
            driver.close();
        }
    }

    @BeforeEach
    void seedMaterials() {
        long company = ThreadLocalRandom.current().nextLong(1_000_000_000L, Long.MAX_VALUE - 1);
        scope = new Scope(Long.toString(company), "603");
        otherHandover = new Scope(scope.companyId(), "604");
        otherCompany = new Scope(Long.toString(company + 1), "603");
        oldFact = saveCandidate(scope, QUESTION, "3001", "7101", "1,200원", "구단가표.xlsx", "2행",
                LocalDate.of(2026, 10, 1));
        newFact = saveCandidate(scope, QUESTION, "3002", "7102", "1,300원", "신단가표.xlsx", "5행",
                LocalDate.of(2026, 11, 1));
    }

    @AfterEach
    void removeTestGraphs() {
        driver.executableQuery("""
                MATCH (node)
                WHERE (node:DraftGraphUpdate OR node:DraftFact OR node:Chunk OR
                       node:ApprovedGraphVersion OR node:ApprovedFact OR node:ApprovedSource)
                  AND node.companyId IN $companies AND node.handoverId IN ['603', '604']
                DETACH DELETE node
                """).withParameters(Map.of("companies", List.of(scope.companyId(), otherCompany.companyId()))).execute();
    }

    @Test
    void keepsTheAuthorsConfirmedCandidateAndPreviousValuesWithSources() {
        assertTrue(updates.findLatest(scope, LATEST_ITEM).isEmpty());
        assertEquals(ApplyResult.APPLIED, updates.confirmLatest(scope, confirmation(1, oldFact)));
        var selection = updates.findLatest(scope, LATEST_ITEM).orElseThrow();

        assertEquals(1, selection.savedVersion());
        assertEquals("1,200원", selection.latest().value());
        assertEquals("구단가표.xlsx", selection.latest().sources().getFirst().fileName());
        assertEquals(List.of("1,300원"), selection.previous().stream().map(v -> v.value()).toList());
        assertEquals("5행", selection.previous().getFirst().sources().getFirst().location());
        assertEquals(2, drafts.findDraft(scope).size());
        assertEquals(List.of(1, 2), counts("LATEST_CONFIRMATION", LATEST_ITEM));
    }

    @Test
    void keepsEditedTextAndAuthorWhilePreservingConfirmedMaterialForComparison() {
        updates.confirmLatest(scope, confirmation(1, newFact));
        assertEquals(ApplyResult.APPLIED, updates.applyWorkEdit(scope, edit(7, "1,400원", newFact)));
        var answer = updates.findWorkEdit(scope, QUESTION).orElseThrow();

        assertEquals("1,400원", answer.value());
        assertEquals(new AuthorSource("901", "701"), answer.source());
        var comparison = answer.materialComparison().orElseThrow();
        assertEquals("1,300원", comparison.value());
        assertEquals("7102", comparison.sources().getFirst().chunkId());
        assertEquals("1,300원", updates.findLatest(scope, LATEST_ITEM).orElseThrow().latest().value());
        assertEquals(2, drafts.findDraft(scope).size());

        updates.applyWorkEdit(scope, edit(8, "1,300원", newFact));
        assertTrue(updates.findWorkEdit(scope, QUESTION).orElseThrow().materialComparison().isEmpty());
    }

    @Test
    void keepsTheHighestVersionAfterConcurrentAndRepeatedJobsWithoutDuplicateLinks() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> updates.confirmLatest(scope, confirmation(2, oldFact)));
            var second = executor.submit(() -> updates.confirmLatest(scope, confirmation(3, newFact)));
            first.get(20, TimeUnit.SECONDS);
            assertEquals(ApplyResult.APPLIED, second.get(20, TimeUnit.SECONDS));
        }
        assertEquals(ApplyResult.ALREADY_APPLIED, updates.confirmLatest(scope, confirmation(3, newFact)));
        assertEquals(ApplyResult.STALE, updates.confirmLatest(scope, confirmation(2, oldFact)));
        assertEquals(newFact, updates.findLatest(scope, LATEST_ITEM).orElseThrow().latest().factId());
        assertEquals(List.of(1, 2), counts("LATEST_CONFIRMATION", LATEST_ITEM));

        updates.applyWorkEdit(scope, edit(9, "최신 작성 내용", newFact));
        assertEquals(ApplyResult.ALREADY_APPLIED, updates.applyWorkEdit(scope, edit(9, "최신 작성 내용", newFact)));
        assertEquals(ApplyResult.STALE, updates.applyWorkEdit(scope, edit(8, "이전 작성 내용", oldFact)));
        assertEquals("최신 작성 내용", updates.findWorkEdit(scope, QUESTION).orElseThrow().value());
        assertEquals(List.of(1, 1), counts("WORK_EDIT", QUESTION));
    }

    @Test
    void rejectsForeignAndDifferentQuestionFactsWithoutChangingTheCurrentSelection() {
        updates.confirmLatest(scope, confirmation(1, newFact));
        var foreign = saveCandidate(otherCompany, QUESTION, "3003", "7103", "다른 회사", "다른파일.xlsx",
                "6행", LocalDate.of(2026, 12, 1));
        var wrongQuestion = saveCandidate(scope, "802", "3004", "7104", "정산 주기", "정산.xlsx",
                "2행", LocalDate.of(2026, 11, 1));

        assertThrows(IllegalArgumentException.class, () -> updates.confirmLatest(scope,
                new LatestConfirmation(LATEST_ITEM, 2, foreign, List.of(oldFact, foreign))));
        assertThrows(IllegalArgumentException.class, () -> updates.applyWorkEdit(scope, edit(1, "새 내용", wrongQuestion)));
        assertEquals(newFact, updates.findLatest(scope, LATEST_ITEM).orElseThrow().latest().factId());
        assertTrue(updates.findWorkEdit(scope, QUESTION).isEmpty());
        assertTrue(updates.findLatest(otherHandover, LATEST_ITEM).isEmpty());
        assertTrue(updates.findLatest(otherCompany, LATEST_ITEM).isEmpty());
    }

    @Test
    void supportsAuthorOnlyEditsAndPreventsLateJobsFromRestoringClearedText() {
        assertTrue(drafts.findDraft(otherHandover).isEmpty());
        assertEquals(ApplyResult.APPLIED, updates.applyWorkEdit(otherHandover, edit(4, "직접 작성", null)));
        assertEquals("직접 작성", updates.findWorkEdit(otherHandover, QUESTION).orElseThrow().value());
        assertTrue(updates.findWorkEdit(otherHandover, QUESTION).orElseThrow().materialComparison().isEmpty());

        updates.applyWorkEdit(scope, edit(5, "임시 작성", oldFact));
        updates.applyWorkEdit(scope, edit(6, "  ", oldFact));
        assertEquals(ApplyResult.STALE, updates.applyWorkEdit(scope, edit(5, "임시 작성", oldFact)));
        assertTrue(updates.findWorkEdit(scope, QUESTION).isEmpty());
        assertEquals(List.of(1, 0), counts("WORK_EDIT", QUESTION));
    }

    @Test
    void leavesThePublishedGraphAndItsSourcesUnchanged() {
        UUID revision = UUID.randomUUID();
        var approval = new GraphApprovalSnapshot(List.of(new Item(QUESTION, "주요 거래처 단가", "1,500원", null,
                List.of(new Citation(Target.CONTENT, Kind.AUTHOR, "901", null, null, null)))));
        approved.prepare(scope, revision, approval);
        approved.publish(scope, revision);

        updates.confirmLatest(scope, confirmation(1, oldFact));
        updates.applyWorkEdit(scope, edit(2, "1,700원", oldFact));
        assertEquals("1,700원", updates.findWorkEdit(scope, QUESTION).orElseThrow().value());
        assertEquals(approval.items(), approved.findPublished(scope, revision));
        assertEquals("1,500원", approved.findPublishedAnswer(scope, revision, QUESTION).orElseThrow().value());
    }

    private LatestConfirmation confirmation(long version, String selection) {
        return new LatestConfirmation(LATEST_ITEM, version, selection, List.of(oldFact, newFact));
    }

    private static WorkEdit edit(long version, String text, String materialFactId) {
        return new WorkEdit(QUESTION, "901", version, "701", text, materialFactId);
    }

    private static String saveCandidate(Scope scope, String question, String material, String chunk, String value,
                                        String file, String location, LocalDate date) {
        var request = new GraphExtractionRequest(scope, material,
                List.of(new Chunk(chunk, value, location)), List.of(new Question(question, null, "거래처 정보", true)));
        var response = new GraphExtractionResponse(List.of(
                new Fact(question, "거래처 정보", value, null, Map.of(), List.of(chunk))
        ), List.of());
        assertEquals(1, drafts.saveDraft(request, response, new MaterialSource(file, date)).savedFactCount());
        return drafts.findDraft(scope).stream().filter(fact -> fact.materialId().equals(material))
                .findFirst().orElseThrow().factId();
    }

    private List<Integer> counts(String kind, String target) {
        var row = driver.executableQuery("""
                MATCH (change:DraftGraphUpdate {
                    companyId: $company, handoverId: $handover, kind: $kind, targetId: $target
                })
                OPTIONAL MATCH (change)-[edge:DRAFT_EVIDENCE]->(:DraftFact)
                RETURN count(DISTINCT change) AS changes, count(edge) AS links
                """).withParameters(Map.of("company", scope.companyId(), "handover", scope.handoverId(),
                "kind", kind, "target", target)).execute().records().getFirst();
        return List.of(row.get("changes").asInt(), row.get("links").asInt());
    }
}
