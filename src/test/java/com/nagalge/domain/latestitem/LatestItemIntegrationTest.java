package com.nagalge.domain.latestitem;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// API-027 최신본 확정 목록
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

    private String suffix;
    private Cookie supervisor, writer;
    private long company, handover, chunk;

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
            expectError(mvc.perform(get(path(id)).cookie(writer)), 404, "NOT_FOUND");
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

    // ---- 준비 ----

    private static String path(Object handoverId) {
        return BASE + "/handovers/" + handoverId + "/latest-items";
    }

    private ResultActions list(Cookie who) throws Exception {
        return mvc.perform(get(path(handover)).cookie(who));
    }

    private static void expectError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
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
