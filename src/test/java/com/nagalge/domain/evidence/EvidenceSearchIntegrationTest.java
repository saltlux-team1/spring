package com.nagalge.domain.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nagalge.domain.evidence.repository.EvidenceRepository;
import com.nagalge.domain.evidence.service.Bm25Index;
import com.nagalge.global.security.RunScopes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** IAPI-012 근거 찾기: 내부 토큰 인증, 회사·건 범위, BM25 검색 순서 */
@SpringBootTest
@AutoConfigureMockMvc
class EvidenceSearchIntegrationTest {
    private static final String URL = "/internal/v1/evidence-searches";
    private static final String TOKEN = "test-token";   // src/test/resources/application.properties
    private static final int DIM = 3072;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired EvidenceRepository evidenceRepository;
    @Autowired RunScopes runScopes;
    @MockitoSpyBean Bm25Index bm25Index;

    private long companyA;
    private long companyB;
    private long handover1;
    private long handover2;
    private long handoverB;
    private long material1;

    @BeforeEach
    void setup() {
        // 회사 A: 건1(검색 대상), 건2(다른 건) / 회사 B: 건B(다른 회사)
        companyA = company();
        companyB = company();
        long memberA = member(companyA);
        long memberB = member(companyB);
        handover1 = handover(companyA);
        handover2 = handover(companyA);
        handoverB = handover(companyB);
        material1 = material(companyA, handover1, memberA);
        long material2 = material(companyA, handover2, memberA);
        long materialB = material(companyB, handoverB, memberB);

        // slot 이 같은 벡터끼리 코사인 유사도 1, 다르면 0
        chunk(companyA, handover1, material1, 1, "건1 정답 조각", 1);
        chunk(companyA, handover1, material1, 2, "건1 다른 조각", 2);
        chunk(companyA, handover1, material1, 3, "건1 색인 전 조각", null);
        chunk(companyA, handover2, material2, 1, "건2 조각", 1);
        chunk(companyB, handoverB, materialB, 1, "회사B 조각", 1);
    }

    @Test
    @DisplayName("200: 같은 건의 조각만 단어가 많이 겹치는 순서로 돌려준다")
    void findEvidenceOrdersByMatchingWords() throws Exception {
        mockMvc.perform(search(body(companyA, handover1, "정답 조각", 5)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(3))
                .andExpect(jsonPath("$.candidates[0].text").value("건1 정답 조각"))
                .andExpect(jsonPath("$.candidates[0].score").value(greaterThan(0.0)))
                .andExpect(jsonPath("$.candidates[0].docId").value("DOC-1"))
                .andExpect(jsonPath("$.candidates[*].text").value(not(hasItem("건2 조각"))));
    }

    @Test
    @DisplayName("200: 형태소를 나누지 않고 띄어쓰기와 기호로만 찾는다")
    void findEvidenceSplitsBySpaceAndSymbol() throws Exception {
        mockMvc.perform(search(body(companyA, handover1, "(정답)", 5)))
                .andExpect(jsonPath("$.candidates.length()").value(1));
        for (String none : List.of("정답은", "출장", "?!")) {
            mockMvc.perform(search(body(companyA, handover1, none, 5)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.candidates.length()").value(0));
        }
    }

    @Test
    @DisplayName("200: 조각이 추가되거나 지워지면 바로 반영된다")
    void findEvidenceReflectsChunkChanges() throws Exception {
        String body = body(companyA, handover1, "정답", 5);
        mockMvc.perform(search(body)).andExpect(jsonPath("$.candidates.length()").value(1));
        chunk(companyA, handover1, material1, 4, "새 정답 조각", null);
        mockMvc.perform(search(body)).andExpect(jsonPath("$.candidates.length()").value(2));
        jdbcTemplate.update("delete from chunks where handover_id = ? and chunk_no = 1", handover1);
        mockMvc.perform(search(body))
                .andExpect(jsonPath("$.candidates.length()").value(1))
                .andExpect(jsonPath("$.candidates[0].text").value("새 정답 조각"));
    }

    @Test
    @DisplayName("남겨 둔 벡터 검색도 가까운 순서로 찾는다")
    void searchByVectorOrdersByDistance() {
        String vector = vector(1).stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
        assertThat(evidenceRepository.searchByVector(companyA, handover1, vector, 5))
                .extracting(EvidenceRepository.EvidenceHit::getContent)
                .containsExactly("건1 정답 조각", "건1 다른 조각");
    }

    @Test
    @DisplayName("200: 근거와 출처를 명세 형식으로 돌려준다")
    void findEvidenceReturnsSource() throws Exception {
        mockMvc.perform(search(body(companyA, handover1, "정답", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].evidence.kind").value("chunk"))
                .andExpect(jsonPath("$.candidates[0].evidence.id").isString())
                .andExpect(jsonPath("$.candidates[0].source.kind").value("material"))
                .andExpect(jsonPath("$.candidates[0].source.fileName").value("a.docx"))
                .andExpect(jsonPath("$.candidates[0].source.location").value("p001"))
                .andExpect(jsonPath("$.candidates[0].source.date").value("2026-11-03"));
    }

    @Test
    @DisplayName("200: 자료 날짜가 없으면 date는 null")
    void findEvidenceReturnsNullDate() throws Exception {
        jdbcTemplate.update("update handover_materials set file_dated_at = null where handover_id = ?", handover1);
        mockMvc.perform(search(body(companyA, handover1, "정답", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].source.date").value(nullValue()));
    }

    @Test
    @DisplayName("200: limit만큼만 돌려준다")
    void findEvidenceAppliesLimit() throws Exception {
        mockMvc.perform(search(body(companyA, handover1, "조각", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(1));
    }

    @Test
    @DisplayName("401: 틀린 서비스 토큰")
    void findEvidenceRejectsWrongToken() throws Exception {
        mockMvc.perform(post(URL)
                        .header("Authorization", "Bearer wrong")
                        .header("X-Run-Scope", "test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("SERVICE_UNAUTHORIZED"));
    }

    @Test
    @DisplayName("401: 실행 범위 헤더 없음")
    void findEvidenceRequiresRunScope() throws Exception {
        mockMvc.perform(post(URL)
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("RUN_SCOPE_INVALID"));
    }

    @Test
    @DisplayName("401: 서명이 없거나 바뀐 실행 범위")
    void findEvidenceRejectsForgedRunScope() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        for (String wrong : List.of("test", token + "0")) {
            mockMvc.perform(search(wrong, body(companyA, handover1, "정답", 5)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.businessCode").value("RUN_SCOPE_INVALID"));
        }
    }

    @Test
    @DisplayName("403: 실행 범위와 다른 건이나 회사")
    void findEvidenceRejectsOtherScope() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        for (String other : List.of(body(companyA, handover2, "정답", 5), body(companyB, handoverB, "정답", 5))) {
            mockMvc.perform(search(token, other))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
        }
    }

    @Test
    @DisplayName("403: 다른 실행의 실행 범위")
    void findEvidenceRejectsOtherRun() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c2");
        mockMvc.perform(search(token, body(companyA, handover1, "정답", 5)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
    }

    @Test
    @DisplayName("403: 다른 회사의 건")
    void findEvidenceRejectsOtherCompany() throws Exception {
        mockMvc.perform(search(body(companyB, handover1, "정답", 5)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
    }

    @Test
    @DisplayName("409: 없는 건")
    void findEvidenceRejectsMissingHandover() throws Exception {
        long missing = jdbcTemplate.queryForObject("select coalesce(max(id), 0) + 1000 from handovers", Long.class);
        mockMvc.perform(search(body(companyA, missing, "정답", 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("HANDOVER_UNAVAILABLE"));
    }

    @Test
    @DisplayName("409: 기한이 지난 건")
    @Transactional  // 기한이 지난 건이 DB 에 남으면 자동 종료 테스트에 걸린다
    void findEvidenceRejectsExpiredHandover() throws Exception {
        jdbcTemplate.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", handover1);

        mockMvc.perform(search(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.statusCode").value(409))
                .andExpect(jsonPath("$.businessCode").value("HANDOVER_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("건이 종료되어 실행을 멈췄어요."))
                .andExpect(jsonPath("$.traceId").isString())
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.errors").doesNotExist());
    }

    @Test
    @DisplayName("422: 회사나 건 번호 없음")
    void findEvidenceRequiresScope() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        Map<String, Object> noHandover = Map.of("scope", Map.of("companyId", String.valueOf(companyA)),
                "conversationId", "c1", "queryText", "정답", "queryVector", vector(1), "limit", 5);
        Map<String, Object> noScope = Map.of(
                "conversationId", "c1", "queryText", "정답", "queryVector", vector(1), "limit", 5);

        mockMvc.perform(search(token, objectMapper.writeValueAsString(noHandover)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.errors[0].field").value("scope.handoverId"))
                .andExpect(jsonPath("$.errors[0].reason").value("required"));
        mockMvc.perform(search(token, objectMapper.writeValueAsString(noScope)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_REQUIRED"));
    }

    @Test
    @DisplayName("422: JSON이 아닌 본문")
    void findEvidenceRejectsInvalidJson() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");

        mockMvc.perform(search(token, "{"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.retryable").value(false));
    }

    @Test
    @DisplayName("503: 저장소를 읽지 못함. 다시 시도할 수 있다")
    void findEvidenceReturnsRetryableError() throws Exception {
        doThrow(new UncheckedIOException(new IOException("test")))
                .when(bm25Index).search(anyLong(), anyLong(), anyString(), anyInt());

        mockMvc.perform(search(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.businessCode").value("EVIDENCE_STORE_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true));
    }

    @Test
    @DisplayName("422: 틀린 벡터 차원")
    void findEvidenceRejectsWrongVectorSize() throws Exception {
        mockMvc.perform(search(body(companyA, handover1, "정답", List.of(1.0f, 0.0f), 5)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.errors[0].field").value("queryVector"));
    }

    // ---- 요청 ----

    /** 본문의 회사·건과 같은 실행 범위로 찾는다 */
    private MockHttpServletRequestBuilder search(String body) {
        JsonNode scope = objectMapper.readTree(body).get("scope");
        return search(runScopes.forEvidence(
                scope.get("companyId").asString(), scope.get("handoverId").asString(), "1", "c1"), body);
    }

    private MockHttpServletRequestBuilder search(String runScope, String body) {
        return post(URL)
                .header("Authorization", "Bearer " + TOKEN)
                .header("X-Run-Scope", runScope)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private String body(long companyId, long handoverId, String queryText, int limit) {
        return body(companyId, handoverId, queryText, vector(1), limit);
    }

    private String body(long companyId, long handoverId, String queryText, List<Float> queryVector, int limit) {
        return objectMapper.writeValueAsString(Map.of(
                "scope", Map.of("companyId", String.valueOf(companyId), "handoverId", String.valueOf(handoverId)),
                "conversationId", "c1",
                "queryText", queryText,
                "queryVector", queryVector,
                "limit", limit));
    }

    /** slot 번째(1부터) 값만 1인 3072차원 벡터 */
    private static List<Float> vector(int slot) {
        return IntStream.rangeClosed(1, DIM).mapToObj(i -> i == slot ? 1.0f : 0.0f).toList();
    }

    // ---- 테스트 데이터 ----

    private long company() {
        return jdbcTemplate.queryForObject(
                "insert into companies (name, request_key) values ('회사', gen_random_uuid()) returning id", Long.class);
    }

    private long member(long companyId) {
        return jdbcTemplate.queryForObject(
                "insert into members (company_id, email, password_hash) values (?, ?, 'x') returning id",
                Long.class, companyId, "evidence-" + UUID.randomUUID() + "@example.org");
    }

    private long handover(long companyId) {
        return jdbcTemplate.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'approved', 'ready') returning id
                """, Long.class, companyId);
    }

    private long material(long companyId, long handoverId, long memberId) {
        return jdbcTemplate.queryForObject("""
                insert into handover_materials
                    (company_id, handover_id, origin, file_name, file_format, size_bytes, content_hash, status, added_by,
                     file_dated_at)
                values (?, ?, 'upload', 'a.docx', 'docx', 1, ?, 'succeeded', ?, '2026-11-03 09:00:00+09')
                returning id
                """, Long.class, companyId, handoverId, UUID.randomUUID().toString(), memberId);
    }

    /** slot 이 null 이면 embedding 없이(색인 전) 넣는다 */
    private void chunk(long companyId, long handoverId, long materialId, int no, String content, Integer slot) {
        String embedding = slot == null ? null : vector(slot).stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",", "[", "]"));
        jdbcTemplate.update("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location, doc_id, embedding)
                values (?, ?, ?, ?, ?, 'p001', ?, cast(? as halfvec(3072)))
                """, companyId, handoverId, materialId, no, content, "DOC-" + no, embedding);
    }
}
