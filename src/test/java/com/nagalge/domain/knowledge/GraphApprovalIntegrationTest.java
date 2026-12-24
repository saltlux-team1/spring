package com.nagalge.domain.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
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
import com.nagalge.domain.knowledge.service.GraphApprovalService.AnswerSource;
import com.nagalge.domain.knowledge.service.GraphApprovalService.ApprovedAnswer;
import com.nagalge.domain.knowledge.service.GraphInquiryReplyService;
import com.nagalge.domain.knowledge.service.GraphInquiryReplyService.InquiryEvidence;
import com.nagalge.domain.knowledge.service.GraphInquiryReplyService.InquiryReply;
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
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "NEO4J_TEST_URI", matches = ".+")
class GraphApprovalIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final InquiryReply FIRST_REPLY = new InquiryReply("9501", "정산표는 어디에 제출하나요?",
            "매월 25일까지 재무팀에 정산표를 제출합니다.", "701", Instant.parse("2026-12-22T01:00:00Z"));
    private static final InquiryReply SECOND_REPLY = new InquiryReply("9502", "정산표가 늦으면 누구에게 알리나요?",
            "재무팀 담당자에게 먼저 알려주세요.", "701", Instant.parse("2026-12-22T02:00:00Z"));
    private static Driver driver;
    private static GraphApprovalService approved;
    private static GraphInquiryReplyService inquiries;
    private static GraphPersistenceService draft;

    private Scope scope;
    private Scope otherCompany;
    private Scope otherHandover;
    private UUID revision;
    private GraphApprovalSnapshot snapshot;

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
        approved = new GraphApprovalService(driver, JSON);
        inquiries = new GraphInquiryReplyService(driver, JSON);
        draft = new GraphPersistenceService(driver, JSON);
    }

    @AfterAll
    static void disconnect() {
        if (driver != null) {
            driver.close();
        }
    }

    @BeforeEach
    void loadApproval() throws IOException {
        long company = ThreadLocalRandom.current().nextLong(1_000_000_000L, Long.MAX_VALUE - 1);
        scope = new Scope(Long.toString(company), "601");
        otherCompany = new Scope(Long.toString(company + 1), "601");
        otherHandover = new Scope(scope.companyId(), "602");
        revision = UUID.randomUUID();
        try (var sample = new ClassPathResource("neo4j/approval-snapshot.json").getInputStream()) {
            snapshot = JSON.readValue(sample, GraphApprovalSnapshot.class);
        }
    }

    @AfterEach
    void removeTestGraphs() {
        driver.executableQuery("""
                MATCH (node)
                WHERE (node:ApprovedGraphVersion OR node:ApprovedFact OR node:ApprovedSource OR node:ApprovedInquiryReply
                       OR node:DraftFact OR node:Chunk)
                  AND node.companyId IN $companies AND node.handoverId IN ['601', '602']
                DETACH DELETE node
                """).withParameters(Map.of("companies", List.of(scope.companyId(), otherCompany.companyId()))).execute();
    }

    @Test
    void hidesPendingApprovalAndPublishesFinalValueWithOriginalSource() {
        saveMaterialDraft();
        approved.prepare(scope, revision, snapshot);
        assertTrue(approved.findPublished(scope, revision).isEmpty());
        assertEquals(List.of(1, 2, 3, 3), graphCounts(scope, revision));

        approved.publish(scope, revision);
        var visible = approved.findPublished(scope, revision);
        assertEquals(snapshot.items(), visible);
        var edited = visible.getFirst();
        assertEquals("1,300원", edited.value());
        assertEquals("1,200원", edited.materialValue());
        assertEquals(Kind.AUTHOR, edited.citations().getFirst().kind());
        assertEquals(Target.MATERIAL_VALUE, edited.citations().getLast().target());
        assertEquals("단가표.xlsx", edited.citations().getLast().fileName());
        assertEquals("2행", edited.citations().getLast().location());
        assertEquals("1,200원", draft.findDraft(scope).getFirst().value());
    }

    @Test
    void repeatedAndConcurrentApprovalDoesNotDuplicateNodesOrLinks() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> approved.prepare(scope, revision, snapshot));
            var second = executor.submit(() -> approved.prepare(scope, revision, snapshot));
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        }
        approved.publish(scope, revision);
        approved.prepare(scope, revision, new GraphApprovalSnapshot(snapshot.items().reversed()));
        approved.publish(scope, revision);
        assertEquals(List.of(1, 2, 3, 3), graphCounts(scope, revision));
        assertEquals(snapshot.items(), approved.findPublished(scope, revision));
    }

    @Test
    void rejectsDifferentContentsForAnExistingRevision() {
        approved.prepare(scope, revision, snapshot);
        var changed = authorOnlySnapshot("1,400원");
        assertThrows(IllegalStateException.class, () -> approved.prepare(scope, revision, changed));
        approved.publish(scope, revision);
        assertEquals(snapshot.items(), approved.findPublished(scope, revision));
        assertEquals(List.of(1, 2, 3, 3), graphCounts(scope, revision));
    }

    @Test
    void rollsBackOnlyTheFailedPendingRevision() {
        approved.prepare(scope, revision, snapshot);
        approved.publish(scope, revision);
        UUID failed = UUID.randomUUID();
        approved.prepare(scope, failed, authorOnlySnapshot("1,400원"));

        assertTrue(approved.rollbackPending(scope, failed));
        assertEquals(0, revisionNodeCount(scope, failed));
        assertTrue(approved.findPublished(scope, failed).isEmpty());
        assertThrows(IllegalStateException.class, () -> approved.publish(scope, failed));
        assertFalse(approved.rollbackPending(scope, failed));
        assertFalse(approved.rollbackPending(scope, revision));
        assertEquals(snapshot.items(), approved.findPublished(scope, revision));
    }

    @Test
    void readsOnlyTheRequestedCompanyHandoverAndRevision() {
        approved.prepare(scope, revision, snapshot);
        approved.publish(scope, revision);
        assertTrue(approved.findPublished(otherCompany, revision).isEmpty());
        assertTrue(approved.findPublished(otherHandover, revision).isEmpty());
        assertTrue(approved.findPublished(scope, UUID.randomUUID()).isEmpty());

        approved.prepare(otherCompany, revision, authorOnlySnapshot("2,000원"));
        approved.publish(otherCompany, revision);
        approved.prepare(otherHandover, revision, authorOnlySnapshot("3,000원"));
        approved.publish(otherHandover, revision);

        assertEquals("1,300원", approved.findPublished(scope, revision).getFirst().value());
        assertEquals("2,000원", approved.findPublished(otherCompany, revision).getFirst().value());
        assertEquals("3,000원", approved.findPublished(otherHandover, revision).getFirst().value());
    }

    @Test
    void canPublishAnAuthorOnlyApprovalWithoutADraftGraph() {
        var authored = authorOnlySnapshot("작성자가 정한 정산 절차");
        assertTrue(draft.findDraft(scope).isEmpty());
        approved.prepare(scope, revision, authored);
        approved.publish(scope, revision);
        assertEquals(authored.items(), approved.findPublished(scope, revision));
        assertEquals(List.of(1, 1, 1, 1), graphCounts(scope, revision));
        assertTrue(draft.findDraft(scope).isEmpty());
    }

    @Test
    void fakeBetaReadsThePublishedAnswerAndExcludesTheComparisonSource() {
        saveMaterialDraft();
        assertTrue(askBeta(scope, revision, "한빛상사 단가 얼마야?").isEmpty());
        approved.prepare(scope, revision, snapshot);
        assertTrue(askBeta(scope, revision, "한빛상사 단가 얼마야?").isEmpty());
        approved.publish(scope, revision);

        var answer = askBeta(scope, revision, "한빛상사 단가 얼마야?").orElseThrow();
        assertEquals(new ApprovedAnswer("801", "주요 거래처 단가", "1,300원",
                List.of(new AnswerSource(Kind.AUTHOR, "901", null, null, null))), answer);
        assertFalse(JSON.writeValueAsString(answer).contains("1,200원"));
        assertEquals("1,200원", draft.findDraft(scope).getFirst().value());
    }

    @Test
    void fakeBetaReturnsApprovedFileLocationAndNoEvidenceForAnUnansweredQuestion() {
        approved.prepare(scope, revision, snapshot);
        approved.publish(scope, revision);

        var answer = askBeta(scope, revision, "정산은 언제 해?").orElseThrow();
        assertEquals(new ApprovedAnswer("802", "정산 주기", "매월 말일", List.of(
                new AnswerSource(Kind.MATERIAL, "7003", "단가표.xlsx", "5행", "2026-11-03"))), answer);
        assertTrue(askBeta(scope, revision, "담당자는 누구야?").isEmpty());
    }

    @Test
    void fakeBetaUsesTheExactPublishedVersionAssignedToTheQuestion() {
        approved.prepare(scope, revision, snapshot);
        approved.publish(scope, revision);
        UUID newer = UUID.randomUUID();
        approved.prepare(scope, newer, authorOnlySnapshot("1,400원"));

        assertTrue(askBeta(scope, newer, "한빛상사 단가 얼마야?").isEmpty());
        assertEquals("1,300원", askBeta(scope, revision, "한빛상사 단가 얼마야?").orElseThrow().value());
        approved.publish(scope, newer);
        assertEquals("1,400원", askBeta(scope, newer, "한빛상사 단가 얼마야?").orElseThrow().value());
        assertEquals("1,300원", askBeta(scope, revision, "한빛상사 단가 얼마야?").orElseThrow().value());
    }

    @Test
    void fakeBetaCannotFindAnswersFromAnotherCompanyOrHandover() {
        approved.prepare(otherCompany, revision, authorOnlySnapshot("2,000원"));
        approved.publish(otherCompany, revision);
        approved.prepare(otherHandover, revision, authorOnlySnapshot("3,000원"));
        approved.publish(otherHandover, revision);

        assertTrue(askBeta(scope, revision, "한빛상사 단가 얼마야?").isEmpty());
        assertEquals("2,000원", askBeta(otherCompany, revision, "한빛상사 단가 얼마야?").orElseThrow().value());
        assertEquals("3,000원", askBeta(otherHandover, revision, "한빛상사 단가 얼마야?").orElseThrow().value());
    }

    private static Optional<ApprovedAnswer> askBeta(Scope scope, UUID graphRevision, String question) {
        // The test fixes the question-to-form match so the real Neo4j evidence lookup can be tested.
        String questionId = switch (question) {
            case "한빛상사 단가 얼마야?" -> "801";
            case "정산은 언제 해?" -> "802";
            case "담당자는 누구야?" -> "803";
            default -> throw new IllegalArgumentException("Unknown test question");
        };
        return approved.findPublishedAnswer(scope, graphRevision, questionId);
    }

    @Test
    void publishesAnInquiryAsIndependentEvidenceWithoutChangingTheApprovedForm() {
        publishInitialApproval();
        UUID next = UUID.randomUUID();
        assertEquals(next, inquiries.prepareReply(scope, revision, next, FIRST_REPLY));
        assertTrue(inquiries.findPublishedReplies(scope, next).isEmpty());
        assertTrue(inquiries.findPublishedReplies(scope, revision).isEmpty());

        approved.publish(scope, next);
        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry")), inquiries.findPublishedReplies(scope, next));
        assertEquals(snapshot.items(), approved.findPublished(scope, next));
        assertEquals(snapshot.items(), approved.findPublished(scope, revision));
        assertEquals(List.of(1, 0), inquiryNodeAndFormLinkCounts(scope, next));
        assertEquals(List.of(0, 0), inquiryNodeAndFormLinkCounts(scope, revision));
    }

    @Test
    void copiesEarlierInquiryRepliesAndPreservesWhatEachPublishedVersionCanRead() {
        publishInitialApproval();
        UUID second = inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY);
        approved.publish(scope, second);
        UUID third = inquiries.prepareReply(scope, second, UUID.randomUUID(), SECOND_REPLY);
        approved.publish(scope, third);

        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry")), inquiries.findPublishedReplies(scope, second));
        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry"), new InquiryEvidence(SECOND_REPLY, "inquiry")),
                inquiries.findPublishedReplies(scope, third));
        assertEquals(snapshot.items(), approved.findPublished(scope, third));
        assertEquals(List.of(2, 0), inquiryNodeAndFormLinkCounts(scope, third));
    }

    @Test
    void retriesReturnTheSameVersionAndCompletedRepliesCannotBeRewritten() {
        publishInitialApproval();
        UUID second = inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY);
        assertEquals(second, inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY));
        approved.publish(scope, second);
        assertEquals(second, inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY));
        assertEquals(second, inquiries.prepareReply(scope, second, UUID.randomUUID(), FIRST_REPLY));

        var changed = new InquiryReply(FIRST_REPLY.inquiryId(), FIRST_REPLY.question(), "다른 답변",
                FIRST_REPLY.answeredBy(), FIRST_REPLY.answeredAt());
        assertThrows(IllegalStateException.class,
                () -> inquiries.prepareReply(scope, second, UUID.randomUUID(), changed));
        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry")), inquiries.findPublishedReplies(scope, second));
        assertEquals(List.of(1, 0), inquiryNodeAndFormLinkCounts(scope, second));
    }

    @Test
    void rollsBackOnlyTheFailedInquiryVersionAndAllowsARetry() {
        publishInitialApproval();
        UUID failed = inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY);
        assertEquals(List.of(1, 0), inquiryNodeAndFormLinkCounts(scope, failed));
        assertTrue(approved.rollbackPending(scope, failed));
        assertEquals(0, revisionNodeCount(scope, failed));
        assertTrue(inquiries.findPublishedReplies(scope, failed).isEmpty());
        assertEquals(snapshot.items(), approved.findPublished(scope, revision));

        UUID retry = inquiries.prepareReply(scope, revision, UUID.randomUUID(), FIRST_REPLY);
        approved.publish(scope, retry);
        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry")), inquiries.findPublishedReplies(scope, retry));
    }

    @Test
    void requiresAPublishedBaseInTheSameCompanyAndHandover() {
        UUID next = UUID.randomUUID();
        approved.prepare(scope, revision, snapshot);
        assertThrows(IllegalStateException.class, () -> inquiries.prepareReply(scope, revision, next, FIRST_REPLY));
        assertEquals(0, revisionNodeCount(scope, next));

        approved.publish(scope, revision);
        assertThrows(IllegalStateException.class, () -> inquiries.prepareReply(otherCompany, revision, next, FIRST_REPLY));
        assertThrows(IllegalStateException.class, () -> inquiries.prepareReply(otherHandover, revision, next, FIRST_REPLY));
        assertThrows(IllegalArgumentException.class, () -> new InquiryReply("9503", "무응답 문의", " ",
                FIRST_REPLY.answeredBy(), FIRST_REPLY.answeredAt()));
        inquiries.prepareReply(scope, revision, next, FIRST_REPLY);
        approved.publish(scope, next);
        assertTrue(inquiries.findPublishedReplies(otherCompany, next).isEmpty());
        assertTrue(inquiries.findPublishedReplies(otherHandover, next).isEmpty());
    }

    @Test
    void concurrentRepliesUseSuccessiveVersionsInsteadOfCreatingBranches() throws Exception {
        publishInitialApproval();
        UUID firstAttempt = UUID.randomUUID();
        UUID secondAttempt = UUID.randomUUID();
        UUID winner = null;
        int rejected = 0;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> inquiries.prepareReply(scope, revision, firstAttempt, FIRST_REPLY));
            var second = executor.submit(() -> inquiries.prepareReply(scope, revision, secondAttempt, SECOND_REPLY));
            for (var attempt : List.of(first, second)) {
                try {
                    UUID applied = attempt.get(20, TimeUnit.SECONDS);
                    assertNull(winner);
                    winner = applied;
                } catch (ExecutionException e) {
                    assertInstanceOf(IllegalStateException.class, e.getCause());
                    rejected++;
                }
            }
        }
        assertNotNull(winner);
        assertEquals(1, rejected);
        boolean firstWon = winner.equals(firstAttempt);
        UUID later = firstWon ? secondAttempt : firstAttempt;
        assertEquals(0, revisionNodeCount(scope, later));
        approved.publish(scope, winner);
        inquiries.prepareReply(scope, winner, later, firstWon ? SECOND_REPLY : FIRST_REPLY);
        approved.publish(scope, later);
        assertEquals(List.of(new InquiryEvidence(FIRST_REPLY, "inquiry"), new InquiryEvidence(SECOND_REPLY, "inquiry")),
                inquiries.findPublishedReplies(scope, later));
    }

    private void publishInitialApproval() {
        approved.prepare(scope, revision, snapshot);
        approved.publish(scope, revision);
    }

    private static List<Integer> inquiryNodeAndFormLinkCounts(Scope scope, UUID revision) {
        var row = driver.executableQuery("""
                MATCH (reply:ApprovedInquiryReply {
                    companyId: $company, handoverId: $handover, graphRevision: $revision
                })
                OPTIONAL MATCH (reply)-[connection]-(:ApprovedFact)
                RETURN count(DISTINCT reply) AS replies, count(connection) AS formLinks
                """).withParameters(revisionParameters(scope, revision)).execute().records().getFirst();
        return List.of(row.get("replies").asInt(), row.get("formLinks").asInt());
    }

    private static GraphApprovalSnapshot authorOnlySnapshot(String value) {
        return new GraphApprovalSnapshot(List.of(new Item(
                "801", "주요 거래처 단가", value, null,
                List.of(new Citation(Target.CONTENT, Kind.AUTHOR, "901", null, null, null))
        )));
    }

    private void saveMaterialDraft() {
        var request = new GraphExtractionRequest(scope, "3001",
                List.of(new Chunk("7002", "한빛상사 단가 1,200원", "2행")),
                List.of(new Question("801", null, "주요 거래처 단가", true)));
        var result = new GraphExtractionResponse(List.of(
                new Fact("801", "주요 거래처 단가", "1,200원", null, Map.of(), List.of("7002"))
        ), List.of());
        assertEquals(1, draft.saveDraft(request, result, new MaterialSource("단가표.xlsx", null)).savedFactCount());
    }

    private static List<Integer> graphCounts(Scope scope, UUID revision) {
        var row = driver.executableQuery("""
                MATCH (version:ApprovedGraphVersion {
                    companyId: $company, handoverId: $handover, graphRevision: $revision
                })-[:HAS_APPROVED_FACT]->(fact:ApprovedFact)
                   -[edge:APPROVED_EVIDENCE]->(source:ApprovedSource)
                RETURN count(DISTINCT version) AS versions, count(DISTINCT fact) AS facts,
                       count(DISTINCT source) AS sources, count(edge) AS edges
                """).withParameters(revisionParameters(scope, revision)).execute().records().getFirst();
        return List.of(row.get("versions").asInt(), row.get("facts").asInt(),
                row.get("sources").asInt(), row.get("edges").asInt());
    }

    private static int revisionNodeCount(Scope scope, UUID revision) {
        return driver.executableQuery("""
                MATCH (node {companyId: $company, handoverId: $handover, graphRevision: $revision})
                RETURN count(node) AS nodes
                """).withParameters(revisionParameters(scope, revision)).execute().records().getFirst()
                .get("nodes").asInt();
    }

    private static Map<String, Object> revisionParameters(Scope scope, UUID revision) {
        return Map.of("company", scope.companyId(), "handover", scope.handoverId(), "revision", revision.toString());
    }
}
