package com.nagalge.domain.latestitem;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.knowledge.dto.DraftGraphRound;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// API-027 최신본 확정 목록, API-028 최신본 확정. 그래프는 값만 돌려주는 가짜를 쓴다
@SpringBootTest
@AutoConfigureMockMvc
class LatestItemIntegrationTest {
    private static final String BASE = "/api/v1";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    @MockitoBean GraphPersistenceService graphPersistenceService;
    @MockitoSpyBean AuditService auditService;

    private String suffix;
    private Cookie supervisor, writer;
    private long company, handover, chunk;
    private final List<DraftFact> facts = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        suffix = UUID.randomUUID().toString();
        Member owner = accounts.create(
                "owner" + suffix + "@example.org", companies.save(new Member.Company("회사")), "test");
        owner.grant("company_admin");
        owner.grant("supervisor");
        owner = members.save(owner);
        company = Long.parseLong(owner.company.id());
        supervisor = mvc.perform(post(BASE + "/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", owner.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        handover = createHandover("a", "b");
        writer = signup("a");
        chunk = insertChunk(handover, Long.parseLong(owner.id()));
        jdbc.update("update handovers set material_status = 'completed' where id = ?", handover);
        insertJob("succeeded");
        when(graphPersistenceService.findDraft(any())).thenAnswer(call -> List.copyOf(facts));
    }

    // ---- 목록 ----

    @Test
    @DisplayName("200: 항목마다 후보 값, 날짜, 출처, 추천을 준다")
    void listsItemsWithCandidates() throws Exception {
        long item = insertItem(handover, "결제일", "한빛상사", "waiting");
        long undated = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        long latest = insertCandidate(handover, item, chunk, "매월 15일", "2026-11-15", true);

        list(writer).andExpect(status().isOk()).andExpect(content().json("""
                {"items":[{"id":"%d","label":"결제일","subject":"한빛상사","status":"waiting","candidates":[
                  {"id":"%d","value":"매월 10일","decidedOn":null,"proposed":false,"confirmed":false,
                   "source":{"fileName":"계약서.pdf","location":"2쪽","fileDatedAt":"2026-10-15T09:00:00+09:00"}},
                  {"id":"%d","value":"매월 15일","decidedOn":"2026-11-15","proposed":true,"confirmed":false,
                   "source":{"fileName":"계약서.pdf","location":"2쪽","fileDatedAt":"2026-10-15T09:00:00+09:00"}}
                ]}]}
                """.formatted(item, undated, latest), JsonCompareMode.STRICT));
    }

    @Test
    @DisplayName("200: 파일 날짜를 모르면 null, 확정한 값은 confirmed로 준다")
    void listsConfirmedValueWithoutFileDate() throws Exception {
        long item = insertItem(handover, "단가", "", "confirmed");
        long candidate = insertCandidate(handover, item, chunk, "1,200원", null, false);
        jdbc.update("update latest_candidates set is_confirmed = true where id = ?", candidate);
        jdbc.update("update handover_materials set file_dated_at = null where handover_id = ?", handover);

        list(writer).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].status").value("confirmed"))
                .andExpect(jsonPath("$.items[0].subject").value(""))
                .andExpect(jsonPath("$.items[0].candidates[0].confirmed").value(true))
                .andExpect(jsonPath("$.items[0].candidates[0].source.fileDatedAt").isEmpty());
    }

    @Test
    @DisplayName("200: 값이 다른 항목이 없으면 빈 목록이다")
    void listsEmpty() throws Exception {
        list(writer).andExpect(status().isOk())
                .andExpect(content().json("{\"items\":[]}", JsonCompareMode.STRICT));
    }

    @Test
    @DisplayName("200: 같은 회사의 다른 건에 있는 항목은 주지 않는다")
    void hidesItemsOfOtherHandover() throws Exception {
        long other = createHandover("x", "y");
        insertItem(other, "결제일", "", "waiting");

        list(writer).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    // ---- 권한 ----

    @Test
    @DisplayName("401: 로그인하지 않음")
    void rejectsAnonymous() throws Exception {
        mvc.perform(get(path(handover))).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"));
    }

    @Test
    @DisplayName("403: 전환 전 C와 B는 볼 수 없다")
    void rejectsSupervisorAndSuccessor() throws Exception {
        Cookie successor = signup("b");

        expectError(list(supervisor), 403, "FORBIDDEN");
        expectError(list(successor), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("직접 작성으로 전환하면 C만 볼 수 있다")
    void allowsOnlySupervisorAfterDirectWrite() throws Exception {
        mvc.perform(post(BASE + "/handovers/" + handover + "/direct-write").cookie(supervisor)
                .header("Idempotency-Key", UUID.randomUUID())).andExpect(status().isOk());

        list(supervisor).andExpect(status().isOk());
        list(writer).andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("403: 작성 중이 아닌 건")
    void rejectsWhenNotDrafting() throws Exception {
        jdbc.update("update handovers set status = 'approval_pending' where id = ?", handover);

        expectError(list(writer), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("404: 없는 건, 형식이 틀린 ID, 참여하지 않는 건")
    void hidesUnknownHandover() throws Exception {
        long other = createHandover("x", "y");

        for (Object id : new Object[]{999999999L, "abc", other}) {
            expectError(mvc.perform(get(path(id)).cookie(writer)), 404, "NOT_FOUND")
                    .andExpect(jsonPath("$.items").doesNotExist());
        }
    }

    // ---- 처리 상태 ----

    @ParameterizedTest(name = "자료 {0}: {1}")
    @CsvSource({"collecting, MATERIAL_PROCESSING", "processing, MATERIAL_PROCESSING", "failed, MATERIAL_FAILED"})
    @DisplayName("409: 자료 처리가 완료되지 않음")
    void rejectsUntilMaterialCompleted(String materialStatus, String code) throws Exception {
        jdbc.update("update handovers set material_status = ? where id = ?", materialStatus, handover);

        expectError(list(writer), 409, code);
    }

    @ParameterizedTest(name = "최신본 고르기 {0}: {1}")
    @CsvSource({"waiting, MATERIAL_PROCESSING", "running, MATERIAL_PROCESSING", "failed, MATERIAL_FAILED"})
    @DisplayName("409: 지난번에 성공했어도 마지막 최신본 고르기가 끝나지 않았거나 실패함")
    void rejectsUntilLatestPicked(String jobStatus, String code) throws Exception {
        insertJob(jobStatus);

        expectError(list(writer), 409, code);
    }

    @Test
    @DisplayName("409: 최신본 고르기를 등록한 적이 없음")
    void rejectsWhenNeverPicked() throws Exception {
        jdbc.update("delete from jobs where handover_id = ?", handover);

        expectError(list(writer), 409, "MATERIAL_PROCESSING");
    }

    // ---- 확정 ----

    @Test
    @DisplayName("202: 고른 값을 확정하고 감사 기록과 그래프 반영 작업을 하나씩 남긴다")
    void confirmsSelectedCandidate() throws Exception {
        long item = insertItem(handover, "결제일", "", "waiting");
        long old = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        insertCandidate(handover, item, chunk, "매월 15일", "2026-11-15", true);
        addFact("fact-old", "매월 10일", null);
        addFact("fact-latest", "매월 15일", "2026-11-15");

        JsonNode response = json.readTree(confirm(writer, select(item, old)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsByteArray());

        assertEquals(1, response.path("confirmedCount").asInt());
        assertFalse(response.has("notice"));
        list(writer).andExpect(jsonPath("$.items[0].status").value("confirmed"))
                .andExpect(jsonPath("$.items[0].candidates[0].confirmed").value(true))
                .andExpect(jsonPath("$.items[0].candidates[1].confirmed").value(false));
        assertEquals(1, countAudits());

        String payload = jdbc.queryForObject(
                "select payload::text from jobs where id = ? and kind = 'graph_update' and status = 'waiting'",
                String.class, response.path("jobId").asLong());
        DraftGraphRound round = json.readValue(payload, DraftGraphRound.class);
        assertEquals("fact-old", round.confirmations().getFirst().selectedFactId());
        assertEquals(List.of("fact-latest", "fact-old"), round.confirmations().getFirst().candidateFactIds());
        assertEquals(questionId(), round.draft().questions().getFirst().questionId());
        assertEquals("매월 10일", round.draft().confirmedValues().getFirst().value());
        assertEquals(questionId(), round.draft().confirmedValues().getFirst().questionId());
        assertEquals(List.of(Long.toString(chunk)), round.draft().confirmedValues().getFirst().sourceChunkIds());
    }

    @Test
    @DisplayName("202: 값이 다른 항목이 없어도 빈 목록으로 확정하면 초안으로 이어진다")
    void confirmsEmptyList() throws Exception {
        confirm(writer, "").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.confirmedCount").value(0))
                .andExpect(jsonPath("$.jobId").isNotEmpty())
                .andExpect(jsonPath("$.notice").doesNotExist());

        assertEquals(1, countGraphJobs());
    }

    @Test
    @DisplayName("202: 두 창에서 확정하면 먼저 저장한 값만 남고 작업을 다시 시작하지 않는다")
    void keepsFirstConfirmation() throws Exception {
        long item = insertItem(handover, "결제일", "", "waiting");
        long first = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        long second = insertCandidate(handover, item, chunk, "매월 15일", null, false);
        addFact("fact-1", "매월 10일", null);
        addFact("fact-2", "매월 15일", null);
        confirm(writer, select(item, first)).andExpect(status().isAccepted());

        confirm(writer, select(item, second)).andExpect(status().isAccepted())
                .andExpect(content().json("""
                        {"confirmedCount":0,"jobId":null,"notice":"already_done"}
                        """, JsonCompareMode.STRICT));

        assertEquals(first, confirmedCandidate(item));
        assertEquals(1, countGraphJobs());
        assertEquals(1, countAudits());
    }

    @Test
    @DisplayName("202: 같은 키로 다시 보내면 처음 응답을 그대로 준다")
    void replaysSameKey() throws Exception {
        UUID key = UUID.randomUUID();
        String first = confirm(writer, "", key).andReturn().getResponse().getContentAsString();

        String second = confirm(writer, "", key).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();

        assertEquals(first, second);
        expectError(confirm(writer, select(1, 1), key), 409, "IDEMPOTENCY_CONFLICT");
    }

    @Test
    @DisplayName("202: 다시 확정하면 바뀐 항목만 반영하고 초안 작업은 등록하지 않는다")
    void reconfirmsOnlyChangedItems() throws Exception {
        long kept = insertItem(handover, "단가", "", "waiting");
        long price = insertCandidate(handover, kept, chunk, "1,200원", null, false);
        long item = insertItem(handover, "결제일", "", "waiting");
        long day = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        long newDay = insertCandidate(handover, item, chunk, "매월 15일", null, false);
        addFact("fact-price", "1,200원", null);
        addFact("fact-1", "매월 10일", null);
        addFact("fact-2", "매월 15일", null);
        confirm(writer, select(kept, price) + "," + select(item, day)).andExpect(status().isAccepted());
        jdbc.update("""
                update latest_items set status = 'reconfirm', confirmed_at = null, confirmed_by = null where id = ?
                """, item);

        // 이미 확정한 항목은 보내지 않아도 된다
        confirm(writer, select(item, newDay)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.confirmedCount").value(1))
                .andExpect(jsonPath("$.jobId").isNotEmpty());

        assertEquals(newDay, confirmedCandidate(item));
        assertEquals(price, confirmedCandidate(kept));
        Map<String, Object> job = jdbc.queryForMap("""
                select dedupe_key, payload::text as payload from jobs
                where handover_id = ? and kind = 'graph_update' order by id desc limit 1
                """, handover);
        assertTrue(job.get("dedupe_key").toString().startsWith("graph-update:reconfirm:"));
        JsonNode payload = json.readTree(job.get("payload").toString());
        assertEquals(1, payload.path("confirmations").size());
        assertEquals("fact-2", payload.at("/confirmations/0/selectedFactId").asString());
        assertFalse(payload.has("draft"));
    }

    @Test
    @DisplayName("422: 고르지 않은 항목이 있거나 목록에 없는 값을 고름")
    void rejectsUnselectedAndUnknown() throws Exception {
        long item = insertItem(handover, "결제일", "", "waiting");
        long candidate = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        long other = insertItem(handover, "단가", "", "waiting");
        long otherCandidate = insertCandidate(handover, other, chunk, "1,200원", null, false);
        String valid = select(item, candidate) + "," + select(other, otherCandidate);

        expectUnselected(confirm(writer, ""), item, other);
        expectUnselected(confirm(writer, select(item, candidate)), other);
        expectUnselected(confirm(writer, select(item, otherCandidate) + "," + select(other, otherCandidate)), item);
        expectUnselected(confirm(writer, valid + "," + select(999999999L, candidate)), 999999999L);

        assertNothingSaved();
    }

    @Test
    @DisplayName("422: 같은 항목을 두 번 보냄, 형식이 틀린 ID, 목록이나 키가 없음")
    void rejectsInvalidRequest() throws Exception {
        long item = insertItem(handover, "결제일", "", "waiting");
        long candidate = insertCandidate(handover, item, chunk, "매월 10일", null, false);

        expectError(confirm(writer, select(item, candidate) + "," + select(item, candidate)),
                422, "VALIDATION_FAILED").andExpect(jsonPath("$.items").doesNotExist());
        expectError(confirm(writer, "{\"latestItemId\":\"abc\",\"candidateId\":\"1\"}"), 422, "VALIDATION_FAILED");
        expectError(confirm(writer, "null"), 422, "VALIDATION_FAILED");
        expectError(mvc.perform(post(path(handover) + "/confirm").cookie(writer).contentType("application/json")
                .content("{}").header("Idempotency-Key", UUID.randomUUID())), 422, "VALIDATION_FAILED");
        expectError(mvc.perform(post(path(handover) + "/confirm").cookie(writer).contentType("application/json")
                .content("{\"selections\":[]}")), 422, "VALIDATION_FAILED");
        // UUID로 읽히지만 형식이 틀린 키
        expectError(mvc.perform(post(path(handover) + "/confirm").cookie(writer).contentType("application/json")
                .content("{\"selections\":[]}").header("Idempotency-Key", "1-1-1-1-1")), 422, "VALIDATION_FAILED");

        assertNothingSaved();
    }

    @Test
    @DisplayName("401, 403, 404: 로그인하지 않음, 쓰는 사람이 아님, 없는 건")
    void rejectsConfirmWithoutPermission() throws Exception {
        expectError(mvc.perform(post(path(handover) + "/confirm").contentType("application/json")
                .content("{\"selections\":[]}").header("Idempotency-Key", UUID.randomUUID())),
                401, "UNAUTHENTICATED");
        expectError(confirm(supervisor, ""), 403, "FORBIDDEN");
        expectError(confirm(signup("b"), ""), 403, "FORBIDDEN");
        expectError(mvc.perform(post(path("abc") + "/confirm").cookie(writer).contentType("application/json")
                .content("{\"selections\":[]}").header("Idempotency-Key", UUID.randomUUID())), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("202: 직접 작성으로 전환하면 C가 확정한다")
    void allowsSupervisorToConfirmAfterDirectWrite() throws Exception {
        mvc.perform(post(BASE + "/handovers/" + handover + "/direct-write").cookie(supervisor)
                .header("Idempotency-Key", UUID.randomUUID())).andExpect(status().isOk());

        confirm(supervisor, "").andExpect(status().isAccepted());
        confirm(writer, "").andExpect(status().is4xxClientError());
    }

    @ParameterizedTest(name = "건 {0}, 자료 {1}: {2}")
    @CsvSource({"approval_pending, completed, APPROVAL_PENDING", "approved, completed, HANDOVER_NOT_DRAFTING",
            "drafting, collecting, MATERIAL_PROCESSING", "drafting, processing, MATERIAL_PROCESSING",
            "drafting, failed, MATERIAL_FAILED"})
    @DisplayName("409: 건이나 자료의 상태 때문에 확정할 수 없음")
    void rejectsConfirmByStatus(String handoverStatus, String materialStatus, String code) throws Exception {
        jdbc.update("update handovers set status = ?, material_status = ? where id = ?",
                handoverStatus, materialStatus, handover);

        expectError(confirm(writer, ""), 409, code);
        assertNothingSaved();
    }

    @Test
    @DisplayName("409: 최신본 고르기가 끝나지 않음")
    void rejectsConfirmUntilPicked() throws Exception {
        insertJob("running");

        expectError(confirm(writer, ""), 409, "MATERIAL_PROCESSING");
    }

    @Test
    @DisplayName("503: 감사 기록에 실패하면 확정도 작업도 저장하지 않는다")
    void savesNothingWhenAuditFails() throws Exception {
        long item = insertItem(handover, "결제일", "", "waiting");
        long candidate = insertCandidate(handover, item, chunk, "매월 10일", null, false);
        addFact("fact-1", "매월 10일", null);
        doThrow(new BusinessException(ErrorCode.AUDIT_WRITE_FAILED))
                .when(auditService).record(any(), any(), any(), any(), any(), any());

        expectError(confirm(writer, select(item, candidate)), 503, "AUDIT_WRITE_FAILED");

        assertNothingSaved();
        list(writer).andExpect(jsonPath("$.items[0].status").value("waiting"));
    }

    // ---- 준비 ----

    private ResultActions confirm(Cookie who, String selections) throws Exception {
        return confirm(who, selections, UUID.randomUUID());
    }

    private ResultActions confirm(Cookie who, String selections, UUID key) throws Exception {
        return mvc.perform(post(path(handover) + "/confirm").cookie(who).contentType("application/json")
                .content("{\"selections\":[" + selections + "]}").header("Idempotency-Key", key));
    }

    private static String select(long item, long candidate) {
        return "{\"latestItemId\":\"%d\",\"candidateId\":\"%d\"}".formatted(item, candidate);
    }

    private void addFact(String factId, String value, String decidedOn) {
        facts.add(new DraftFact(factId, "1", questionId(), "결제일", value, decidedOn, Map.of(),
                List.of(new Source(Long.toString(chunk), "계약서.pdf", "2쪽", null, "material"))));
    }

    private String questionId() {
        return jdbc.queryForObject("select id::text from handover_questions where handover_id = ?",
                String.class, handover);
    }

    private long confirmedCandidate(long item) {
        return jdbc.queryForObject("select id from latest_candidates where latest_item_id = ? and is_confirmed",
                Long.class, item);
    }

    private int countGraphJobs() {
        return jdbc.queryForObject("select count(*) from jobs where handover_id = ? and kind = 'graph_update'",
                Integer.class, handover);
    }

    private int countAudits() {
        return jdbc.queryForObject("select count(*) from audit_logs where handover_id = ? and action = 'edited'",
                Integer.class, handover);
    }

    private void assertNothingSaved() {
        assertEquals(0, countGraphJobs());
        assertEquals(0, countAudits());
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from latest_candidates where handover_id = ? and is_confirmed",
                Integer.class, handover));
    }

    private static String path(Object handoverId) {
        return BASE + "/handovers/" + handoverId + "/latest-items";
    }

    private ResultActions list(Cookie who) throws Exception {
        return mvc.perform(get(path(handover)).cookie(who));
    }

    private static ResultActions expectError(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    private static void expectUnselected(ResultActions result, Long... itemIds) throws Exception {
        String[] ids = Arrays.stream(itemIds).map(String::valueOf).toArray(String[]::new);
        expectError(result, 422, "UNSELECTED_ITEMS").andExpect(jsonPath("$.items", contains(ids)));
    }

    private long createHandover(String writerName, String successorName) throws Exception {
        String body = """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"%s@example.org","role":"predecessor"},
                "successor":{"email":"%s@example.org"}}
                """.formatted(writerName + suffix, successorName + suffix);
        byte[] response = mvc.perform(post(BASE + "/handovers").cookie(supervisor).contentType("application/json")
                        .content(body).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray();

        return json.readTree(response).at("/handover/id").asLong();
    }

    private Cookie signup(String name) throws Exception {
        notifications.deliver();
        String token = mockingDetails(mail).getInvocations().stream()
                .map(invocation -> (Notification.Mail) invocation.getArgument(0))
                .filter(sent -> sent.to().equals(name + suffix + "@example.org") && sent.kind().equals("invitation"))
                .findFirst().orElseThrow().content().split("/invitations/")[1];

        return mvc.perform(post(BASE + "/invitations/" + token + "/signup").contentType("application/json")
                        .content("{\"password\":\"test\",\"passwordConfirm\":\"test\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private long insertChunk(long handoverId, long memberId) {
        long material = insert("""
                insert into handover_materials (company_id, handover_id, origin, file_name, file_format, size_bytes,
                                                content_hash, status, added_by, file_dated_at)
                values (?, ?, 'upload', '계약서.pdf', 'pdf', 1, repeat('a', 64), 'succeeded', ?, '2026-10-15T00:00:00Z')
                returning id
                """, company, handoverId, memberId);

        return insert("""
                insert into chunks (company_id, handover_id, material_id, chunk_no, content, location)
                values (?, ?, ?, 1, '본문', '2쪽') returning id
                """, company, handoverId, material);
    }

    private void insertJob(String status) {
        boolean finished = status.equals("succeeded") || status.equals("failed");
        boolean running = status.equals("running");
        jdbc.update("""
                insert into jobs (company_id, handover_id, kind, status, round_key, dedupe_key, run_at, finished_at,
                                  lease_token, lease_expires_at)
                values (?, ?, 'latest_pick', ?, gen_random_uuid(), ?, 'infinity',
                        case when ? then now() end,
                        case when ? then gen_random_uuid() end,
                        case when ? then now() + interval '1 hour' end)
                """, company, handover, status, UUID.randomUUID().toString(), finished, running, running);
    }

    private long insertItem(long handoverId, String label, String subject, String status) {
        return insert("""
                insert into latest_items (company_id, handover_id, label, subject, status)
                values (?, ?, ?, ?, ?) returning id
                """, company, handoverId, label, subject, status);
    }

    private long insertCandidate(long handoverId, long item, long chunkId, String value, String decidedOn,
                                 boolean proposed) {
        return insert("""
                insert into latest_candidates (company_id, handover_id, latest_item_id, chunk_id, value_text,
                                               decided_on, is_proposed)
                values (?, ?, ?, ?, ?, cast(? as date), ?) returning id
                """, company, handoverId, item, chunkId, value, decidedOn, proposed);
    }

    private long insert(String sql, Object... values) {
        return jdbc.queryForObject(sql, Long.class, values);
    }
}
