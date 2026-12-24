package com.nagalge.domain.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.service.Bm25Index;
import com.nagalge.global.security.RunScopes;
import org.junit.jupiter.api.BeforeEach;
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

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/* IAPI-012 근거 찾기: 내부 토큰 인증, 회사·건 범위, BM25 검색 순서 */
@SpringBootTest
@AutoConfigureMockMvc
class EvidenceSearchIntegrationTest {
    private static final String URL = "/internal/v1/evidence-searches";
    private static final String TOKEN = "test-token";   // src/test/resources/application.properties
    private static final int DIM = 3072;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired EvidenceRepository evidence;
    @Autowired RunScopes runScopes;
    @MockitoSpyBean Bm25Index bm25Index;

    private long companyA, companyB, handover1, handover2, handoverB, material1;

    @BeforeEach
    void setup() {
        // 회사 A: 건1(검색 대상), 건2(다른 건) / 회사 B: 건B(다른 회사)
        companyA = company();
        companyB = company();
        long memberA = member(companyA), memberB = member(companyB);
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
    void 같은_건의_조각만_단어가_많이_겹치는_순서로_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, "정답 조각", 5)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(3))
                .andExpect(jsonPath("$.candidates[0].text").value("건1 정답 조각"))
                .andExpect(jsonPath("$.candidates[0].score").value(greaterThan(0.0)))
                .andExpect(jsonPath("$.candidates[0].docId").value("DOC-1"))
                .andExpect(jsonPath("$.candidates[*].text").value(not(hasItem("건2 조각"))));
    }

    @Test
    void 형태소를_나누지_않고_띄어쓰기와_기호로만_찾는다() throws Exception {
        mvc.perform(search(body(companyA, handover1, "(정답)", 5)))
                .andExpect(jsonPath("$.candidates.length()").value(1));
        for (String none : List.of("정답은", "출장", "?!")) {
            mvc.perform(search(body(companyA, handover1, none, 5)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.candidates.length()").value(0));
        }
    }

    @Test
    void 조각이_추가되거나_지워지면_바로_반영된다() throws Exception {
        String body = body(companyA, handover1, "정답", 5);
        mvc.perform(search(body)).andExpect(jsonPath("$.candidates.length()").value(1));
        chunk(companyA, handover1, material1, 4, "새 정답 조각", null);
        mvc.perform(search(body)).andExpect(jsonPath("$.candidates.length()").value(2));
        jdbc.update("delete from chunks where handover_id = ? and chunk_no = 1", handover1);
        mvc.perform(search(body))
                .andExpect(jsonPath("$.candidates.length()").value(1))
                .andExpect(jsonPath("$.candidates[0].text").value("새 정답 조각"));
    }

    @Test
    void 남겨_둔_벡터_검색도_가까운_순서로_찾는다() {
        String vector = vector(1).stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
        assertThat(evidence.searchByVector(companyA, handover1, vector, 5))
                .extracting(EvidenceRepository.EvidenceHit::getContent)
                .containsExactly("건1 정답 조각", "건1 다른 조각");
    }

    @Test
    void 근거와_출처를_명세_형식으로_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, "정답", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].evidence.kind").value("chunk"))
                .andExpect(jsonPath("$.candidates[0].evidence.id").isString())
                .andExpect(jsonPath("$.candidates[0].source.kind").value("material"))
                .andExpect(jsonPath("$.candidates[0].source.fileName").value("a.docx"))
                .andExpect(jsonPath("$.candidates[0].source.location").value("p001"))
                .andExpect(jsonPath("$.candidates[0].source.date").value("2026-11-03"));
    }

    @Test
    void 자료_날짜가_없으면_date는_null() throws Exception {
        jdbc.update("update handover_materials set file_dated_at = null where handover_id = ?", handover1);
        mvc.perform(search(body(companyA, handover1, "정답", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].source.date").value(nullValue()));
    }

    @Test
    void limit_만큼만_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, "조각", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(1));
    }

    @Test
    void 토큰이_틀리면_401() throws Exception {
        mvc.perform(post(URL)
                        .header("Authorization", "Bearer wrong")
                        .header("X-Run-Scope", "test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("SERVICE_UNAUTHORIZED"));
    }

    @Test
    void 실행_범위_헤더가_없으면_401() throws Exception {
        mvc.perform(post(URL)
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("RUN_SCOPE_INVALID"));
    }

    @Test
    void 서명이_없거나_바뀐_실행_범위면_401() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        for (String wrong : List.of("test", token + "0")) {
            mvc.perform(search(wrong, body(companyA, handover1, "정답", 5)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.businessCode").value("RUN_SCOPE_INVALID"));
        }
    }

    @Test
    void 실행_범위와_다른_건이나_회사를_찾으면_403() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        for (String other : List.of(body(companyA, handover2, "정답", 5), body(companyB, handoverB, "정답", 5))) {
            mvc.perform(search(token, other))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
        }
    }

    @Test
    void 다른_실행의_실행_범위면_403() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c2");
        mvc.perform(search(token, body(companyA, handover1, "정답", 5)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
    }

    @Test
    void 다른_회사의_건이면_403() throws Exception {
        mvc.perform(search(body(companyB, handover1, "정답", 5)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
    }

    @Test
    void 없는_건이면_409() throws Exception {
        long missing = jdbc.queryForObject("select coalesce(max(id), 0) + 1000 from handovers", Long.class);
        mvc.perform(search(body(companyA, missing, "정답", 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("HANDOVER_UNAVAILABLE"));
    }

    @Test
    @Transactional  // 기한이 지난 건이 DB 에 남으면 자동 종료 테스트에 걸린다
    void 기한이_지난_건이면_409() throws Exception {
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", handover1);

        mvc.perform(search(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.statusCode").value(409))
                .andExpect(jsonPath("$.businessCode").value("HANDOVER_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("건이 종료되어 실행을 멈췄어요."))
                .andExpect(jsonPath("$.traceId").isString())
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.errors").doesNotExist());
    }

    @Test
    void 회사나_건_번호가_없으면_422() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");
        Map<String, Object> noHandover = Map.of("scope", Map.of("companyId", String.valueOf(companyA)),
                "conversationId", "c1", "queryText", "정답", "queryVector", vector(1), "limit", 5);
        Map<String, Object> noScope = Map.of(
                "conversationId", "c1", "queryText", "정답", "queryVector", vector(1), "limit", 5);

        mvc.perform(search(token, json.writeValueAsString(noHandover)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.errors[0].field").value("scope.handoverId"))
                .andExpect(jsonPath("$.errors[0].reason").value("required"));
        mvc.perform(search(token, json.writeValueAsString(noScope)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_REQUIRED"));
    }

    @Test
    void 본문이_JSON이_아니면_422() throws Exception {
        String token = runScopes.forEvidence(String.valueOf(companyA), String.valueOf(handover1), "1", "c1");

        mvc.perform(search(token, "{"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.retryable").value(false));
    }

    @Test
    void 저장소를_읽지_못하면_다시_시도할_수_있는_503() throws Exception {
        doThrow(new UncheckedIOException(new IOException("test")))
                .when(bm25Index).search(anyLong(), anyLong(), anyString(), anyInt());

        mvc.perform(search(body(companyA, handover1, "정답", 5)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.businessCode").value("EVIDENCE_STORE_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true));
    }

    @Test
    void 벡터_차원이_틀리면_422() throws Exception {
        mvc.perform(search(body(companyA, handover1, "정답", List.of(1.0f, 0.0f), 5)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.businessCode").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.errors[0].field").value("queryVector"));
    }

    // ---- 요청 ----

    /** 본문의 회사·건과 같은 실행 범위로 찾는다 */
    private MockHttpServletRequestBuilder search(String body) {
        var scope = json.readTree(body).get("scope");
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
        return json.writeValueAsString(Map.of(
                "scope", Map.of("companyId", String.valueOf(companyId), "handoverId", String.valueOf(handoverId)),
                "conversationId", "c1",
                "queryText", queryText,
                "queryVector", queryVector,
                "limit", limit));
    }

    /** slot 번째(1부터) 칸만 1인 3072차원 벡터 */
    private static List<Float> vector(int slot) {
        return IntStream.rangeClosed(1, DIM).mapToObj(i -> i == slot ? 1.0f : 0.0f).toList();
    }

    // ---- 테스트 데이터 ----

    private long company() {
        return jdbc.queryForObject(
                "insert into companies (name, request_key) values ('회사', gen_random_uuid()) returning id", Long.class);
    }

    private long member(long companyId) {
        return jdbc.queryForObject(
                "insert into members (company_id, email, password_hash) values (?, ?, 'x') returning id",
                Long.class, companyId, "evidence-" + UUID.randomUUID() + "@example.org");
    }

    private long handover(long companyId) {
        return jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'approved', 'ready') returning id
                """, Long.class, companyId);
    }

    private long material(long companyId, long handoverId, long memberId) {
        return jdbc.queryForObject("""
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
        jdbc.update("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location, doc_id, embedding)
                values (?, ?, ?, ?, ?, 'p001', ?, cast(? as halfvec(3072)))
                """, companyId, handoverId, materialId, no, content, "DOC-" + no, embedding);
    }
}
