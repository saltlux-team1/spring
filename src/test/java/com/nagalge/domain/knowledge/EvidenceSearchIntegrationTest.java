package com.nagalge.domain.knowledge;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/* IAPI-012 근거 찾기: 내부 토큰 인증, 회사·건 범위, 벡터 검색 순서 */
@SpringBootTest
@AutoConfigureMockMvc
class EvidenceSearchIntegrationTest {
    private static final String URL = "/internal/v1/evidence-searches";
    private static final String TOKEN = "test-token";   // src/test/resources/application.properties
    private static final int DIM = 3072;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private long companyA, companyB, handover1, handover2, handoverB;

    @BeforeEach
    void setup() {
        // 회사 A: 건1(검색 대상), 건2(다른 건) / 회사 B: 건B(다른 회사)
        companyA = company();
        companyB = company();
        long memberA = member(companyA), memberB = member(companyB);
        handover1 = handover(companyA);
        handover2 = handover(companyA);
        handoverB = handover(companyB);
        long material1 = material(companyA, handover1, memberA);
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
    void 같은_건의_조각만_가까운_순서로_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, vector(1), 5)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(2))
                .andExpect(jsonPath("$.candidates[0].text").value("건1 정답 조각"))
                .andExpect(jsonPath("$.candidates[0].score").value(1.0))
                .andExpect(jsonPath("$.candidates[0].docId").value("DOC-1"))
                .andExpect(jsonPath("$.candidates[1].text").value("건1 다른 조각"));
    }

    @Test
    void 근거와_출처를_명세_형식으로_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, vector(1), 1)))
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
        mvc.perform(search(body(companyA, handover1, vector(1), 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].source.date").value(nullValue()));
    }

    @Test
    void limit_만큼만_돌려준다() throws Exception {
        mvc.perform(search(body(companyA, handover1, vector(1), 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates.length()").value(1));
    }

    @Test
    void 토큰이_틀리면_401() throws Exception {
        mvc.perform(post(URL)
                        .header("Authorization", "Bearer wrong")
                        .header("X-Run-Scope", "test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, vector(1), 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("SERVICE_UNAUTHORIZED"));
    }

    @Test
    void 실행_범위_헤더가_없으면_401() throws Exception {
        mvc.perform(post(URL)
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(companyA, handover1, vector(1), 5)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("RUN_SCOPE_INVALID"));
    }

    @Test
    void 다른_회사의_건이면_403() throws Exception {
        mvc.perform(search(body(companyB, handover1, vector(1), 5)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("GRAPH_SCOPE_MISMATCH"));
    }

    @Test
    void 없는_건이면_409() throws Exception {
        long missing = jdbc.queryForObject("select coalesce(max(id), 0) + 1000 from handovers", Long.class);
        mvc.perform(search(body(companyA, missing, vector(1), 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.businessCode").value("HANDOVER_UNAVAILABLE"));
    }

    @Test
    void 벡터_차원이_틀리면_422() throws Exception {
        mvc.perform(search(body(companyA, handover1, List.of(1.0f, 0.0f), 5)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("queryVector"));
    }

    // ---- 요청 ----

    private MockHttpServletRequestBuilder search(String body) {
        return post(URL)
                .header("Authorization", "Bearer " + TOKEN)
                .header("X-Run-Scope", "test")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private String body(long companyId, long handoverId, List<Float> queryVector, int limit) {
        return json.writeValueAsString(Map.of(
                "scope", Map.of("companyId", String.valueOf(companyId), "handoverId", String.valueOf(handoverId)),
                "conversationId", "c1",
                "queryText", "테스트",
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
