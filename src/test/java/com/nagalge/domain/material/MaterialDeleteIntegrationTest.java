package com.nagalge.domain.material;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.repository.AuditRepository;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Chunk;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Question;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse;
import com.nagalge.domain.knowledge.dto.GraphExtractionResponse.Fact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.GraphRebuildJobWorker;
import com.nagalge.domain.material.service.storage.MaterialStorage;
import com.nagalge.domain.material.service.storage.OriginalCleaner;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.FileSystemUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

/** API-023 자료 삭제 (SRC-005) */
@SpringBootTest
@AutoConfigureMockMvc
class MaterialDeleteIntegrationTest {
    private static final String NEO4J = "NEO4J_TEST_URI";
    private static final Path DIR = directory();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accounts;
    @Autowired CompanyRepository companies;
    @Autowired OriginalCleaner originalCleaner;
    @Autowired GraphPersistenceService graphPersistenceService;
    @Autowired GraphRebuildJobWorker graphRebuildJobWorker;
    @Autowired Driver neo4j;
    @MockitoSpyBean MaterialStorage materialStorage;
    @MockitoSpyBean AuditRepository auditRepository;

    private long company, handover, member;
    private Cookie writer, supervisor;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("nagalge.storage.dir", DIR::toString);
    }

    private static Path directory() {
        try {
            return Files.createTempDirectory("nagalge-delete-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void deleteDirectory() throws IOException {
        FileSystemUtils.deleteRecursively(DIR);
    }

    @BeforeEach
    void setup() throws Exception {
        Member.Company saved = companies.save(new Member.Company("회사"));
        company = Long.parseLong(saved.id());
        String writerEmail = "delete-" + UUID.randomUUID() + "@example.org";
        String supervisorEmail = "delete-" + UUID.randomUUID() + "@example.org";
        member = Long.parseLong(accounts.create(writerEmail, saved, "test").id());
        long supervisorId = Long.parseLong(accounts.create(supervisorEmail, saved, "test").id());
        jdbc.update("update members set is_supervisor = true where id = ?", supervisorId);
        handover = handover();
        joinHandover(supervisorId, writerEmail);
        writer = login(writerEmail);
        supervisor = login(supervisorEmail);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from handovers where company_id = ?", company);
        if (System.getenv(NEO4J) != null)
            neo4j.executableQuery("MATCH (node) WHERE node.companyId = $company DETACH DELETE node")
                    .withParameters(Map.of("company", Long.toString(company))).execute();
    }

    // ---- 삭제 ----

    @Test
    @DisplayName("200: 자료, 조각, 원본을 지우고 용량을 돌려주며 수집 중으로 바꾼다")
    void deletesMaterialAndItsContents() throws Exception {
        long material = upload("a.pdf", "12345");
        long other = upload("b.pdf", "123");
        chunk(material);
        chunk(other);
        String path = storagePath(material);
        completeRound();

        delete(material, UUID.randomUUID()).andExpect(status().isOk()).andExpect(content().json("""
                {"materialId":"%d","clearedWorkItemCount":0,"materialStatus":"collecting"}
                """.formatted(material), JsonCompareMode.STRICT));

        mvc.perform(get(path() + "/materials").cookie(writer))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(Long.toString(other)))
                .andExpect(jsonPath("$.usedBytes").value(3))
                .andExpect(jsonPath("$.materialStatus").value("collecting"));
        assertEquals(1, count("chunks where handover_id = ?", handover));
        assertFalse(Files.exists(DIR.resolve(path)));
        assertEquals(1, count("audit_logs where handover_id = ? and action = 'deleted' and target_type = 'material'"
                + " and target_id = ? and actor_member_id = ?", handover, material, member));
    }

    @Test
    @DisplayName("지운 뒤 새 파일이 없어도 수집을 끝낼 수 있고, 같은 파일을 다시 올릴 수 있다")
    void allowsFinishAndUploadAgain() throws Exception {
        long material = upload("a.pdf", "12345");
        completeRound();
        delete(material, UUID.randomUUID()).andExpect(status().isOk());

        mvc.perform(post(path() + "/collection/finish").cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(0));
        upload("a.pdf", "12345");
    }

    @Test
    @DisplayName("실패한 파일을 지우면 그 파일의 실패가 건에 남지 않는다")
    void clearsFailureOfDeletedFile() throws Exception {
        long material = upload("a.pdf", "a");
        jdbc.update("update handover_materials set status = 'failed', failure_code = 'PARSE_FAILED' where id = ?",
                material);
        jdbc.update("update handovers set material_status = 'failed' where id = ?", handover);
        jdbc.update("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key,
                                  error_code, finished_at)
                values (?, ?, 'material_process', 'failed', 'material', ?, gen_random_uuid(), ?, 'PARSE_FAILED', now())
                """, company, handover, material, "file/" + UUID.randomUUID());

        delete(material, UUID.randomUUID()).andExpect(status().isOk());

        assertEquals(0, count("jobs where handover_id = ? and error_code is not null", handover));
    }

    @Test
    @DisplayName("같은 키로 다시 보내면 첫 응답을 주고 감사 기록은 1건이다")
    void replaysSameKey() throws Exception {
        long material = upload("a.pdf", "a");
        UUID key = UUID.randomUUID();

        delete(material, key).andExpect(status().isOk());
        delete(material, key).andExpect(status().isOk())
                .andExpect(jsonPath("$.materialId").value(Long.toString(material)));

        assertEquals(1, count("audit_logs where handover_id = ? and target_type = 'material'", handover));
        delete(material, UUID.randomUUID()).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
    }

    @Test
    @DisplayName("자료가 다르면 같은 키를 써도 각각 지운다")
    void separatesKeyByMaterial() throws Exception {
        long material = upload("a.pdf", "a");
        long other = upload("b.pdf", "b");
        UUID key = UUID.randomUUID();

        delete(material, key).andExpect(status().isOk());
        delete(other, key).andExpect(status().isOk())
                .andExpect(jsonPath("$.materialId").value(Long.toString(other)));

        assertEquals(0, count("handover_materials where handover_id = ?", handover));
        assertEquals(2, count("audit_logs where handover_id = ? and target_type = 'material'", handover));
    }

    @Test
    @DisplayName("두 창에서 동시에 지워도 한 번만 지운다")
    void deletesOnceWhenRequestedTogether() throws Exception {
        long material = upload("a.pdf", "a");
        upload("b.pdf", "bb");
        Callable<Integer> request = () -> delete(material, UUID.randomUUID()).andReturn().getResponse().getStatus();

        List<Integer> statuses;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(request);
            var second = executor.submit(request);
            statuses = List.of(first.get(), second.get()).stream().sorted().toList();
        }

        assertEquals(List.of(200, 404), statuses);
        assertEquals(2L, jdbc.queryForObject(
                "select material_total_bytes from handovers where id = ?", Long.class, handover));
        assertEquals(1, count("jobs where handover_id = ? and kind = 'graph_build'", handover));
    }

    // ---- 작업본 ----

    @Test
    @DisplayName("지운 자료만 근거인 AI 항목은 비우고, 다른 자료도 근거인 항목과 사람이 쓴 글은 남긴다")
    void clearsOnlyItemsFromDeletedMaterial() throws Exception {
        long material = upload("a.pdf", "a");
        long deleted = chunk(material);
        long kept = chunk(upload("b.pdf", "b"));
        long onlyDeleted = workItem(1, "매월 15일", "material", null, deleted);
        long bothSources = workItem(2, "1,200원", "material", null, deleted, kept);
        long edited = workItem(3, "김 대리(변경)", "member", "김 대리", deleted);
        long editedOther = workItem(4, "박 과장(변경)", "member", "박 과장", kept);
        long noSource = workItem(5, "출처 없는 글", "material", null);

        delete(material, UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.clearedWorkItemCount").value(1));

        assertEquals("/null/null/1", workItem(onlyDeleted));
        assertEquals("1,200원/material/null/0", workItem(bothSources));
        assertEquals("김 대리(변경)/member/null/0", workItem(edited));
        assertEquals("박 과장(변경)/member/박 과장/0", workItem(editedOther));
        assertEquals("출처 없는 글/material/null/0", workItem(noSource));
        assertEquals(1, count("work_item_sources where work_item_id = ?", bothSources));
        assertEquals(1, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    @Test
    @DisplayName("비운 항목이 없으면 보완 질문을 접수하지 않는다")
    void skipsFollowupWhenNothingWasCleared() throws Exception {
        long material = upload("a.pdf", "a");
        workItem(1, "직접 쓴 글", "member", null, chunk(material));

        delete(material, UUID.randomUUID()).andExpect(jsonPath("$.clearedWorkItemCount").value(0));

        assertEquals(0, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    // ---- 최신본 ----

    @Test
    @DisplayName("확정한 값의 자료를 지우면 다시 확정하게 하고, 보완 질문은 확정한 뒤로 미룬다")
    void requiresReconfirmBeforeFollowup() throws Exception {
        long material = upload("a.pdf", "a");
        long deleted = chunk(material);
        long kept = chunk(upload("b.pdf", "b"));
        long changed = latestItem("결제일", deleted, kept);
        long untouched = latestItem("담당자", kept, deleted);
        workItem(1, "매월 15일", "material", null, deleted);

        delete(material, UUID.randomUUID()).andExpect(jsonPath("$.clearedWorkItemCount").value(1));

        assertEquals("reconfirm", latestStatus(changed));
        assertEquals("confirmed", latestStatus(untouched));
        assertEquals(0, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    @Test
    @DisplayName("고를 값이 하나도 남지 않은 항목은 없애고 보완 질문을 바로 접수한다")
    void removesItemWithoutCandidates() throws Exception {
        long material = upload("a.pdf", "a");
        long deleted = chunk(material);
        latestItem("결제일", deleted, deleted);
        workItem(1, "매월 15일", "material", null, deleted);

        delete(material, UUID.randomUUID()).andExpect(status().isOk());

        assertEquals(0, count("latest_items where handover_id = ?", handover));
        assertEquals(1, count("jobs where handover_id = ? and kind = 'followup'", handover));
    }

    // ---- 정리 ----

    @Test
    @DisplayName("원본을 지우지 못하면 삭제는 성공으로 두고 나중에 다시 지운다")
    void retriesLeftOriginal() throws Exception {
        long material = upload("a.pdf", "a");
        String path = storagePath(material);
        doReturn(false).when(materialStorage).delete(anyString());

        delete(material, UUID.randomUUID()).andExpect(status().isOk());
        originalCleaner.cleanDeleted();
        assertTrue(Files.exists(DIR.resolve(path)));
        assertEquals(1, leftOriginals());

        doCallRealMethod().when(materialStorage).delete(anyString());
        originalCleaner.cleanDeleted();
        assertFalse(Files.exists(DIR.resolve(path)));
        assertEquals(0, leftOriginals());
    }

    @Test
    @DisplayName("접수한 정리 작업이 지운 자료의 임시 그래프만 지운다")
    @EnabledIfEnvironmentVariable(named = NEO4J, matches = ".+")
    void cleanupJobRemovesDraftGraph() throws Exception {
        jdbc.update("update jobs set status = 'succeeded', finished_at = now()"
                + " where kind = 'graph_build' and finished_at is null");
        long material = upload("a.pdf", "a");
        long other = upload("b.pdf", "b");
        saveFact(material, chunk(material));
        saveFact(other, chunk(other));

        delete(material, UUID.randomUUID()).andExpect(status().isOk());
        assertTrue(graphRebuildJobWorker.runNext());

        assertFalse(graphPersistenceService.hasMaterialDrafts(scope(), List.of(Long.toString(material))));
        assertTrue(graphPersistenceService.hasMaterialDrafts(scope(), List.of(Long.toString(other))));
    }

    @Test
    @DisplayName("503: 감사 기록에 실패하면 아무것도 지우지 않는다")
    void keepsEverythingWhenAuditFails() throws Exception {
        long material = upload("a.pdf", "12345");
        long item = workItem(1, "매월 15일", "material", null, chunk(material));
        completeRound();
        doThrow(new DataAccessResourceFailureException("audit")).when(auditRepository).saveAndFlush(any());

        delete(material, UUID.randomUUID())
                .andExpect(status().isServiceUnavailable()).andExpect(code("AUDIT_WRITE_FAILED"));

        assertEquals(1, count("handover_materials where id = ?", material));
        assertEquals("매월 15일/material/null/0", workItem(item));
        assertEquals("completed/5", jdbc.queryForObject(
                "select material_status || '/' || material_total_bytes from handovers where id = ?",
                String.class, handover));
        assertEquals(0, count("jobs where handover_id = ?", handover));
        assertTrue(Files.exists(DIR.resolve(storagePath(material))));
    }

    // ---- 거절 ----

    @Test
    @DisplayName("401, 403, 404: 지금 쓰는 사람만 자기 건의 자료를 지운다")
    void onlyCurrentWriterDeletes() throws Exception {
        long material = upload("a.pdf", "a");
        String url = path() + "/materials/" + material;

        mvc.perform(MockMvcRequestBuilders.delete(url).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
        delete(url, supervisor).andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));
        for (String wrong : List.of("999999999", "abc")) {
            delete(path() + "/materials/" + wrong, writer)
                    .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        }
        // 다른 건의 자료는 자기 건 주소로도 지울 수 없다
        long otherHandover = handover();
        jdbc.update("update handover_materials set handover_id = ? where id = ?", otherHandover, material);
        delete(url, writer).andExpect(status().isNotFound());
        assertEquals(1, count("handover_materials where id = ?", material));
    }

    @Test
    @DisplayName("직접 작성으로 바꾸면 C가 지우고 이전 작성자는 지울 수 없다")
    void supervisorDeletesAfterDirectWrite() throws Exception {
        long material = upload("a.pdf", "a");
        mvc.perform(post(path() + "/direct-write").cookie(supervisor).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk());

        delete(material, UUID.randomUUID()).andExpect(status().isNotFound());
        delete(path() + "/materials/" + material, supervisor).andExpect(status().isOk());
    }

    @Test
    @DisplayName("409: 승인 요청 중, 승인 뒤, 자료 처리 중에는 지울 수 없다")
    void rejectsWhenNotEditable() throws Exception {
        long material = upload("a.pdf", "a");

        jdbc.update("update handovers set material_status = 'processing' where id = ?", handover);
        delete(material, UUID.randomUUID()).andExpect(status().isConflict()).andExpect(code("MATERIAL_PROCESSING"));
        jdbc.update("update handovers set status = 'approval_pending' where id = ?", handover);
        delete(material, UUID.randomUUID()).andExpect(status().isConflict()).andExpect(code("APPROVAL_PENDING"));
        jdbc.update("update handovers set status = 'approved' where id = ?", handover);
        delete(material, UUID.randomUUID()).andExpect(status().isConflict()).andExpect(code("HANDOVER_NOT_DRAFTING"));

        assertEquals(1, count("handover_materials where id = ?", material));
    }

    @Test
    @DisplayName("422: Idempotency-Key가 없거나 UUID가 아니면 거절한다")
    void requiresIdempotencyKey() throws Exception {
        String url = path() + "/materials/" + upload("a.pdf", "a");

        mvc.perform(MockMvcRequestBuilders.delete(url).cookie(writer))
                .andExpect(status().isUnprocessableContent()).andExpect(code("VALIDATION_FAILED"));
        mvc.perform(MockMvcRequestBuilders.delete(url).cookie(writer).header("Idempotency-Key", "1"))
                .andExpect(status().isUnprocessableContent()).andExpect(code("VALIDATION_FAILED"));
    }

    // ---- 준비와 확인 ----

    private String path() {
        return "/api/v1/handovers/" + handover;
    }

    private ResultActions delete(long material, UUID key) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.delete(path() + "/materials/" + material)
                .cookie(writer).header("Idempotency-Key", key));
    }

    private ResultActions delete(String url, Cookie who) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.delete(url).cookie(who).header("Idempotency-Key", UUID.randomUUID()));
    }

    private long upload(String name, String content) throws Exception {
        var file = new MockMultipartFile("files", name, "application/octet-stream", content.getBytes());
        byte[] body = mvc.perform(multipart(path() + "/materials").file(file).cookie(writer)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"))
                .andReturn().getResponse().getContentAsByteArray();
        return Long.parseLong(json.readTree(body).at("/results/0/materialId").asString());
    }

    // 올린 파일을 모두 처리한 것처럼 바꾼다
    private void completeRound() {
        jdbc.update("update handover_materials set status = 'succeeded' where handover_id = ?", handover);
        jdbc.update("update handovers set material_status = 'completed' where id = ?", handover);
    }

    private static ResultMatcher code(String businessCode) {
        return jsonPath("$.businessCode").value(businessCode);
    }

    private Cookie login(String email) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content("{\"email\":\"" + email + "\",\"password\":\"test\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long handover() {
        return insert("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'collecting') returning id
                """, company);
    }

    // 책임자와 작성자(A)가 있는 건으로 만든다
    private void joinHandover(long supervisorId, String email) {
        jdbc.update("insert into handover_access (company_id, handover_id, member_id, role)"
                + " values (?, ?, ?, 'supervisor')", company, handover, supervisorId);
        long invitation = insert("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                                         sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, 'predecessor', ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?)
                returning id
                """, company, handover, email, UUID.randomUUID().toString(), supervisorId, member);
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, 'predecessor', ?)
                """, company, handover, member, invitation);
    }

    private long chunk(long material) {
        return insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 0, '내용', '1행') returning id
                """, company, handover, material);
    }

    // materialValue: '자료와 다름'이 아니면 null
    private long workItem(int order, String text, String sourceType, String materialValue, long... chunks) {
        long question = insert("""
                insert into handover_questions (company_id, handover_id, section_order, section_name, question_order,
                                                question_text, is_required)
                values (?, ?, 9, '업무', ?, '질문', true) returning id
                """, company, handover, order);
        long item = insert("""
                insert into work_items (company_id, handover_id, question_id, content, source_type, material_value)
                values (?, ?, ?, ?, ?, ?) returning id
                """, company, handover, question, text, sourceType, materialValue);
        for (long chunk : chunks) {
            jdbc.update("""
                    insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                    values (?, ?, ?, ?, 'content')
                    """, company, handover, item, chunk);
        }
        return item;
    }

    private String workItem(long item) {
        return jdbc.queryForObject("""
                select concat(content, '/', coalesce(source_type, 'null'), '/', coalesce(material_value, 'null'), '/',
                              lock_version)
                from work_items where id = ?
                """, String.class, item);
    }

    // 첫 번째 조각의 값을 확정한 항목
    private long latestItem(String label, long confirmedChunk, long otherChunk) {
        long item = insert("""
                insert into latest_items (company_id, handover_id, label, status, confirmed_at, confirmed_by)
                values (?, ?, ?, 'confirmed', now(), ?) returning id
                """, company, handover, label, member);
        jdbc.update("""
                insert into latest_candidates (company_id, handover_id, latest_item_id, chunk_id, value_text,
                                               is_confirmed)
                values (?, ?, ?, ?, '새 값', true), (?, ?, ?, ?, '옛 값', false)
                """, company, handover, item, confirmedChunk, company, handover, item, otherChunk);
        return item;
    }

    private String latestStatus(long item) {
        return jdbc.queryForObject("select status from latest_items where id = ?", String.class, item);
    }

    private Scope scope() {
        return new Scope(Long.toString(company), Long.toString(handover));
    }

    private void saveFact(long material, long chunk) {
        var request = new GraphExtractionRequest(scope(), Long.toString(material),
                List.of(new Chunk(Long.toString(chunk), "1,200원", "1행")),
                List.of(new Question("801", "거래", "단가", true)));
        var response = new GraphExtractionResponse(
                List.of(new Fact("801", "단가", "1,200원", null, Map.of(), List.of(Long.toString(chunk)))), List.of());
        graphPersistenceService.saveDraft(request, response, new MaterialSource(material + ".pdf", null));
    }

    private String storagePath(long material) {
        return jdbc.queryForObject("select storage_path from handover_materials where id = ?", String.class, material);
    }

    private long leftOriginals() {
        return count("jobs where handover_id = ? and jsonb_exists(payload, 'storagePath')", handover);
    }

    private long count(String from, Object... args) {
        return jdbc.queryForObject("select count(*) from " + from, Long.class, args);
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
