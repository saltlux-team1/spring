package com.nagalge.domain.material;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.service.MaterialService;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.Cookie;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class MaterialIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired MultipartConfigElement multipartConfig;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired NotificationService notifications;
    @Autowired HandoverService cases;
    @Autowired MaterialService materialService;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
    @MockitoSpyBean HandoverMaterialRepository materialRepository;
    @MockitoSpyBean HandoverRepository handoverRepository;
    @LocalServerPort int port;
    private final String base = "/api/v1";
    private Member owner;
    private Cookie cookie, writer;
    private String suffix, id, path;

    @BeforeEach
    void setup() throws Exception {
        suffix = UUID.randomUUID().toString();
        owner = accounts.create("owner" + suffix + "@example.org", companies.save(new Member.Company("회사")), "test");
        owner.grant("company_admin");
        owner.grant("supervisor");
        owner = members.save(owner);
        cookie = mvc.perform(post(base + "/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", owner.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        String body = """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"a%s@example.org","role":"predecessor"},
                "successor":{"email":"b%s@example.org"}}
                """.formatted(suffix, suffix);
        id = field(mvc.perform(post(base + "/handovers").cookie(cookie).contentType("application/json")
                        .content(body).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated()), "/handover/id");
        path = base + "/handovers/" + id;
        writer = signup(link("a" + suffix + "@example.org"));
    }

    private String field(ResultActions result, String pointer) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).at(pointer).asString();
    }

    private String link(String email) {
        notifications.deliver();
        return mockingDetails(mail).getInvocations().stream()
                .map(i -> (Notification.Mail) i.getArgument(0))
                .filter(m -> m.to().equals(email) && m.kind().equals("invitation"))
                .findFirst().orElseThrow().content().split("/invitations/")[1];
    }

    private Cookie signup(String token) throws Exception {
        return mvc.perform(post(base + "/invitations/" + token + "/signup").contentType("application/json")
                        .content("{\"password\":\"test\",\"passwordConfirm\":\"test\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private static MockMultipartFile file(String name, String content) {
        return new MockMultipartFile("files", name, "application/octet-stream", content.getBytes());
    }

    // 바꿀 자료 ID는 쿼리가 아니라 multipart 본문으로 보낸다
    private static MockPart replaces(String materialId) {
        return new MockPart("replacesMaterialId", materialId.getBytes());
    }

    private ResultActions upload(Cookie who, UUID key, MockMultipartFile... files) throws Exception {
        return uploadTo(path, who, key, files);
    }

    private ResultActions uploadTo(String casePath, Cookie who, UUID key, MockMultipartFile... files) throws Exception {
        MockMultipartHttpServletRequestBuilder req = multipart(casePath + "/materials");
        for (var f : files) req.file(f);
        return mvc.perform(req.cookie(who).header("Idempotency-Key", key));
    }

    private ResultActions materials(String casePath, Cookie who) throws Exception {
        return mvc.perform(get(casePath + "/materials").cookie(who));
    }

    private ResultActions finishCollection(String casePath, Cookie who, UUID key) throws Exception {
        return mvc.perform(post(casePath + "/collection/finish").cookie(who).header("Idempotency-Key", key));
    }

    // 파일을 하나 올리고 AI 서버가 처리한 것처럼 상태를 바꾼다
    private String material(String name, String status, String failureCode) throws Exception {
        String material = field(upload(writer, UUID.randomUUID(), file(name, name))
                .andExpect(jsonPath("$.results[0].outcome").value("accepted")), "/results/0/materialId");
        jdbc.update("update handover_materials set status = ?, failure_code = ? where id = ?",
                status, failureCode, Long.valueOf(material));
        return material;
    }

    private void directWrite(String casePath) throws Exception {
        mvc.perform(post(casePath + "/direct-write").cookie(cookie).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk());
    }

    private record Case(String id, String path, Cookie writer) {}

    // 같은 회사에 건을 하나 더 만들고 작성자로 가입한다
    private Case newCase(String writerRole) throws Exception {
        String body = """
                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                "writer":{"email":"x%s@example.org","role":"%s"},
                "successor":{"email":"y%s@example.org"}}
                """.formatted(suffix, writerRole, suffix);
        String newId = field(mvc.perform(post(base + "/handovers").cookie(cookie).contentType("application/json")
                        .content(body).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isCreated()), "/handover/id");
        return new Case(newId, base + "/handovers/" + newId, signup(link("x" + suffix + "@example.org")));
    }

    private static ResultMatcher code(String businessCode) {
        return jsonPath("$.businessCode").value(businessCode);
    }

    // 422 응답의 errors에 틀린 칸과 이유가 있는지 본다
    private static void invalid(ResultActions result, String field, String reason) throws Exception {
        result.andExpect(status().isUnprocessableContent())
                .andExpect(code("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0].field").value(field))
                .andExpect(jsonPath("$.errors[0].reason").value(reason));
    }


    @Test
    @DisplayName("API-021: 파일마다 결과를 주고, 같은 키는 첫 결과를 돌려주며, 작성자만 올릴 수 있다")
    void uploadAndPermissions() throws Exception {
        UUID key = UUID.randomUUID();
        var first = upload(writer, key, file("보고서.pdf", "a"), file(".env", "x"), file("run.exe", "b"),
                        file("보고서.pdf", "a"), file("사진.JPEG", "c"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(5))
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"))
                .andExpect(jsonPath("$.results[1].reason").value("env_file"))
                .andExpect(jsonPath("$.results[2].reason").value("unsupported_format"))
                .andExpect(jsonPath("$.results[3].reason").value("duplicate"))
                .andExpect(jsonPath("$.results[4].outcome").value("accepted"))
                .andExpect(jsonPath("$.usedBytes").value(2))
                .andExpect(jsonPath("$.limitBytes").value(1073741824));
        // 같은 키로 다시 보내면 같은 결과, 다른 파일이면 충돌
        upload(writer, key, file("보고서.pdf", "a"), file(".env", "x"), file("run.exe", "b"),
                        file("보고서.pdf", "a"), file("사진.JPEG", "c"))
                .andExpect(jsonPath("$.results[0].materialId").value(field(first, "/results/0/materialId")));
        upload(writer, key, file("다른.pdf", "z"))
                .andExpect(status().isConflict()).andExpect(code("IDEMPOTENCY_CONFLICT"));
        upload(writer, UUID.randomUUID(), file("보고서.pdf", "a"))
                .andExpect(jsonPath("$.results[0].reason").value("duplicate"));
        // C는 전환 전에는 올릴 수 없다
        upload(cookie, UUID.randomUUID(), file("c.pdf", "c"))
                .andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));
        Cookie successor = signup(link("b" + suffix + "@example.org"));
        upload(successor, UUID.randomUUID(), file("s.pdf", "s")).andExpect(status().isForbidden());
        mvc.perform(multipart(base + "/handovers/999999999/materials").file(file("x.pdf", "x")).cookie(writer)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isNotFound());
        mvc.perform(multipart(path + "/materials").cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnprocessableContent());
        // 직접 작성으로 바꾸면 C가 쓰고, 권한이 끝난 A에게는 건을 숨긴다
        mvc.perform(post(path + "/direct-write").cookie(cookie).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk());
        upload(writer, UUID.randomUUID(), file("w.pdf", "w"))
                .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        upload(cookie, UUID.randomUUID(), file("c.pdf", "c")).andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"));
    }

    @Test
    @DisplayName("API-021: 실패한 자료만 새 파일 하나로 바꿀 수 있다")
    void replaceFailedMaterial() throws Exception {
        String material = field(upload(writer, UUID.randomUUID(), file("a.docx", "hello")), "/results/0/materialId");
        var replace = multipart(path + "/materials").file(file("a2.docx", "fixed")).part(replaces(material));
        // 실패한 자료만 바꿀 수 있다
        mvc.perform(replace.cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));
        jdbc.update("update handover_materials set status = 'failed', failure_code = 'PARSE_FAILED' where id = ?",
                Long.valueOf(material));
        jdbc.update("update handovers set material_status = 'failed' where id = ?", Long.valueOf(id));
        String added = field(mvc.perform(multipart(path + "/materials").file(file("a2.docx", "fixed"))
                        .part(replaces(material)).cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"))
                .andExpect(jsonPath("$.usedBytes").value(10)), "/results/0/materialId");
        assertEquals(Long.valueOf(material), jdbc.queryForObject(
                "select replaces_material_id from handover_materials where id = ?", Long.class, Long.valueOf(added)));
        assertEquals("collecting", jdbc.queryForObject(
                "select material_status from handovers where id = ?", String.class, Long.valueOf(id)));
        // 파일 두 개와 함께 바꿀 대상을 주면 안 된다
        mvc.perform(multipart(path + "/materials").file(file("b.pdf", "b")).file(file("c.pdf", "c"))
                        .part(replaces(material)).cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnprocessableContent());
        // 1GB를 넘으면 받지 않는다
        jdbc.update("update handovers set material_total_bytes = 1073741824 where id = ?", Long.valueOf(id));
        upload(writer, UUID.randomUUID(), file("d.pdf", "d"))
                .andExpect(jsonPath("$.results[0].reason").value("capacity_exceeded"));
    }

    @Test
    @DisplayName("API-021: 남은 용량을 넘는 파일과 빈 파일만 거절한다")
    void rejectsOnlyFilesThatDoNotFit() throws Exception {
        // 남은 용량이 10바이트면 들어가는 파일은 받고 넘치는 파일과 빈 파일만 거절한다
        jdbc.update("update handovers set material_total_bytes = 1073741814 where id = ?", Long.valueOf(id));
        upload(writer, UUID.randomUUID(), file("big.pdf", "12345678901"), file("small.pdf", "123"),
                        file("empty.pdf", ""), file("fit.pdf", "1234567"), file("over.pdf", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].reason").value("capacity_exceeded"))
                .andExpect(jsonPath("$.results[1].outcome").value("accepted"))
                .andExpect(jsonPath("$.results[2].outcome").value("rejected"))
                .andExpect(jsonPath("$.results[2].reason").value("empty_file"))
                .andExpect(jsonPath("$.results[3].outcome").value("accepted"))
                .andExpect(jsonPath("$.results[4].reason").value("capacity_exceeded"))
                .andExpect(jsonPath("$.usedBytes").value(1073741824));
    }

    @Test
    @DisplayName("API-021: 1GB를 넘는 파일이 있어도 나머지 파일은 받는다")
    void multipartLimitsLetServiceRejectOnlyTheOversizedFile() throws Exception {
        long caseLimit = 1_073_741_824L;
        assertEquals(-1, multipartConfig.getMaxFileSize());
        assertTrue(multipartConfig.getMaxRequestSize() > caseLimit + 1 + 4096);

        var oversized = new MockMultipartFile("files", "oversized.pdf", "application/pdf", new byte[]{1}) {
            @Override
            public long getSize() {
                // 1GB를 디스크에 쓰지 않고 서비스가 받는 파일 크기 정보만 대체한다.
                return caseLimit + 1;
            }
        };
        upload(writer, UUID.randomUUID(), oversized, file("small.pdf", "ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("rejected"))
                .andExpect(jsonPath("$.results[0].reason").value("capacity_exceeded"))
                .andExpect(jsonPath("$.results[1].outcome").value("accepted"))
                .andExpect(jsonPath("$.usedBytes").value(2))
                .andExpect(jsonPath("$.limitBytes").value(caseLimit));
    }

    // MockMvc는 Tomcat을 거치지 않으므로 Tomcat 제한(server.tomcat)은 실제 HTTP로 본다
    @Test
    @DisplayName("API-021: 파일 1,100개와 긴 한글 이름도 받는다")
    void acceptsManyFilesAndLongKoreanName() throws Exception {
        String longName = "가".repeat(250) + ".pdf";
        var form = new StringBuilder();
        for (int i = 0; i < 1100; i++)
            form.append("--part\r\nContent-Disposition: form-data; name=\"files\"; filename=\"")
                    .append(i == 0 ? longName : "f" + i + ".pdf")
                    .append("\"\r\nContent-Type: application/pdf\r\n\r\n").append(i).append("\r\n");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + "/materials"))
                .header("Content-Type", "multipart/form-data; boundary=part")
                .header("Cookie", "nagalge_session=" + writer.getValue())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(form.append("--part--\r\n").toString())).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            var results = json.readTree(response.body()).at("/results");
            assertEquals(1100, results.size());
            assertEquals(longName, results.at("/0/fileName").asString());
            for (var result : results) assertEquals("accepted", result.at("/outcome").asString());
        }
    }

    @Test
    @DisplayName("409: 승인 요청 중이거나 승인된 건에는 올릴 수 없다")
    void onlyDraftingAcceptsFiles() throws Exception {
        cases.review(owner, id, "approval_pending");
        upload(writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isConflict()).andExpect(code("APPROVAL_PENDING"));
        cases.review(owner, id, "approved");
        upload(writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isConflict()).andExpect(code("HANDOVER_NOT_DRAFTING"));
    }

    @Test
    @DisplayName("401: 로그인하지 않으면 올릴 수 없다")
    void requiresLogin() throws Exception {
        mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a"))
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnauthorized()).andExpect(code("UNAUTHENTICATED"));
    }

    @Test
    @DisplayName("422: 잘못된 입력은 필드와 사유를 알려 준다")
    void invalidInputTellsFieldAndReason() throws Exception {
        invalid(mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a")).cookie(writer)),
                "Idempotency-Key", "required");
        for (String malformedKey : List.of("abc", "1-1-1-1-1")) {
            invalid(mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a")).cookie(writer)
                    .header("Idempotency-Key", malformedKey)), "Idempotency-Key", "invalid_format");
        }
        invalid(mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a")).cookie(writer)
                .header("Idempotency-Key", " ")), "Idempotency-Key", "required");
        invalid(upload(writer, UUID.randomUUID()), "files", "required");
        invalid(mvc.perform(multipart(path + "/materials").file(file("b.pdf", "b")).file(file("c.pdf", "c"))
                .part(replaces("1")).cookie(writer)
                .header("Idempotency-Key", UUID.randomUUID())), "files", "invalid_length");
        // 경로의 ID와 달리 본문의 ID는 형식이 틀리면 422다
        invalid(mvc.perform(multipart(path + "/materials").file(file("b.pdf", "b"))
                .part(replaces("abc")).cookie(writer)
                .header("Idempotency-Key", UUID.randomUUID())), "replacesMaterialId", "invalid_format");
    }

    @Test
    @DisplayName("422: 깨진 multipart 요청도 필드와 사유를 알려 준다")
    void malformedMultipartTellsFieldAndReason() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + "/materials"))
                .header("Content-Type", "multipart/form-data")
                .header("Cookie", "nagalge_session=" + writer.getValue())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("multipart body without a boundary"))
                .build();

        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(422, response.statusCode(), response.body());
            var body = json.readTree(response.body());
            assertEquals("VALIDATION_FAILED", body.at("/businessCode").asString());
            assertEquals("files", body.at("/errors/0/field").asString());
            assertEquals("invalid_format", body.at("/errors/0/reason").asString());
        }
    }

    @Test
    @DisplayName("API 문서에 replacesMaterialId가 본문 필드로 나온다")
    void docsShowReplacesMaterialIdInBody() throws Exception {
        String post = "$.paths['/api/v1/handovers/{handoverId}/materials'].post";
        String form = post + ".requestBody.content['multipart/form-data'].schema.properties";
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(form + ".files.type").value("array"))
                .andExpect(jsonPath(form + ".replacesMaterialId.type").value("string"))
                .andExpect(jsonPath(post + ".parameters[?(@.name == 'Idempotency-Key')].in").value(Matchers.contains("header")))
                .andExpect(jsonPath(post + ".parameters[?(@.name == 'Idempotency-Key')].schema.format").value(Matchers.contains("uuid")))
                .andExpect(jsonPath(post + ".parameters[?(@.name == 'replacesMaterialId')]").isEmpty());
    }

    @Test
    @DisplayName("404: 없는 건, 다른 건, 다른 건의 자료는 숨긴다")
    void hidesWhatWriterCannotSee() throws Exception {
        for (String wrong : List.of("abc", "0", "99999999999999999999"))
            uploadTo(base + "/handovers/" + wrong, writer, UUID.randomUUID(), file("a.pdf", "a"))
                    .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        // 같은 회사라도 다른 건에는 올릴 수 없고, 다른 건의 자료를 바꿀 수도 없다
        Case other = newCase("active_predecessor");
        uploadTo(other.path(), writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        String material = field(uploadTo(other.path(), other.writer(), UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isOk()), "/results/0/materialId");
        for (String target : List.of(material, "999999999"))
            mvc.perform(multipart(path + "/materials").file(file("b.pdf", "b"))
                            .part(replaces(target)).cookie(writer)
                            .header("Idempotency-Key", UUID.randomUUID()))
                    .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
    }

    @Test
    @DisplayName("같은 키로 다시 보내도 지금 권한이 없으면 404를 준다")
    void replayChecksCurrentAccess() throws Exception {
        // 재직 중 전임자(A')는 직접 작성으로 바뀌면 건 권한만 끝나고 회사 계정은 남는다
        Case other = newCase("active_predecessor");
        UUID key = UUID.randomUUID();
        String material = field(uploadTo(other.path(), other.writer(), key, file("a.pdf", "a"))
                .andExpect(status().isOk()), "/results/0/materialId");
        // 권한은 그대로이고 상태만 바뀌었으면 첫 응답을 돌려준다
        cases.review(owner, other.id(), "approval_pending");
        uploadTo(other.path(), other.writer(), key, file("a.pdf", "a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].materialId").value(material));
        cases.review(owner, other.id(), "drafting");
        mvc.perform(post(other.path() + "/direct-write").cookie(cookie).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk());
        uploadTo(other.path(), other.writer(), key, file("a.pdf", "a"))
                .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
    }

    @Test
    @DisplayName("API-024: 수집을 끝낸 뒤 올린 파일은 다음 회차에 처리한다")
    void finishCollectionKeepsLaterUploadsForTheNextRound() throws Exception {
        upload(writer, UUID.randomUUID(), file("first.pdf", "1"), file("second.pdf", "2"))
                .andExpect(status().isOk());

        UUID firstKey = UUID.randomUUID();
        finishCollection(path, writer, firstKey).andExpect(status().isAccepted())
                .andExpect(content().json("""
                        {"materialStatus":"processing","queuedCount":2}
                        """, JsonCompareMode.STRICT));

        long caseId = Long.parseLong(id);
        assertEquals(List.of("first.pdf", "second.pdf"), jdbc.queryForList("""
                select m.file_name from jobs j join handover_materials m on j.target_id = m.id
                where j.handover_id = ? and j.company_id = m.company_id and j.handover_id = m.handover_id
                  and j.kind = 'material_process' and j.target_type = 'material' and j.status = 'waiting'
                order by j.id
                """, String.class, caseId));
        assertEquals(1L, jdbc.queryForObject("select count(distinct round_key) from jobs where handover_id = ?",
                Long.class, caseId));
        materials(path, cookie).andExpect(status().isOk())
                .andExpect(jsonPath("$.materialStatus").value("processing"))
                .andExpect(jsonPath("$.pendingCount").value(0));

        assertEquals(ErrorCode.MATERIAL_PROCESSING,
                assertThrows(BusinessException.class, () -> cases.review(owner, id, "approval_pending")).getErrorCode());
        upload(writer, UUID.randomUUID(), file("later.pdf", "3")).andExpect(status().isOk());
        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(2));
        materials(path, writer).andExpect(status().isOk())
                .andExpect(jsonPath("$.pendingCount").value(1));
        assertEquals(2L, jdbc.queryForObject("select count(*) from jobs where handover_id = ?", Long.class, caseId));

        // 워커가 첫 회차를 완료한 뒤 기존 키를 재사용해도 새 회차는 만들어지지 않는다.
        jdbc.update("update handover_materials set status = 'succeeded' where handover_id = ? and file_name <> 'later.pdf'", caseId);
        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where handover_id = ?", caseId);
        jdbc.update("update handovers set material_status = 'collecting' where id = ?", caseId);
        finishCollection(path, writer, firstKey).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(2));
        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(1));
        assertEquals(2L, jdbc.queryForObject("select count(distinct round_key) from jobs where handover_id = ?",
                Long.class, caseId));
    }

    @Test
    @DisplayName("API-024: 수집 끝내기를 동시에 눌러도 회차는 하나만 만든다")
    void concurrentFinishRequestsCreateOneRound() throws Exception {
        upload(writer, UUID.randomUUID(), file("first.pdf", "1")).andExpect(status().isOk());

        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                return finishCollection(path, writer, UUID.randomUUID()).andReturn();
            });
            var second = executor.submit(() -> {
                start.await();
                return finishCollection(path, writer, UUID.randomUUID()).andReturn();
            });
            start.countDown();
            for (var response : List.of(first, second)) {
                var result = response.get(10, TimeUnit.SECONDS).getResponse();
                assertEquals(202, result.getStatus(), result.getContentAsString());
                assertEquals(1, json.readTree(result.getContentAsByteArray()).at("/queuedCount").asInt());
            }
        }
        assertEquals(1L, jdbc.queryForObject("select count(*) from jobs where handover_id = ?",
                Long.class, Long.parseLong(id)));
    }

    @Test
    @DisplayName("API-024: 새 파일 없이 자료 삭제만 있어도 접수한다")
    void finishCollectionAcceptsADeletionOnlyRound() throws Exception {
        long caseId = Long.parseLong(id);
        long companyId = Long.parseLong(owner.company.id());
        Long cleanupJob = jdbc.queryForObject("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key)
                values (?, ?, 'graph_build', 'waiting', 'material', 987, ?, ?)
                returning id
                """, Long.class, companyId, caseId, UUID.randomUUID(), "cleanup/" + id);

        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(content().json("""
                        {"materialStatus":"processing","queuedCount":0}
                        """, JsonCompareMode.STRICT));
        assertEquals(List.of(Long.toString(cleanupJob)), jdbc.queryForList("""
                select jsonb_array_elements_text(payload -> 'cleanupJobIds') from jobs
                where handover_id = ? and kind = 'graph_build' and target_type is null and status = 'waiting'
                """, String.class, caseId));
        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(0));
        assertEquals(2L, jdbc.queryForObject("select count(*) from jobs where handover_id = ?", Long.class, caseId));
    }

    @Test
    @DisplayName("그래프 작업은 파일 처리와 삭제 정리가 모두 성공해야 시작한다")
    void graphRebuildWaitsForBothFileProcessingAndDeletionCleanup() throws Exception {
        upload(writer, UUID.randomUUID(), file("new.pdf", "new")).andExpect(status().isOk());
        long caseId = Long.parseLong(id);
        Long cleanupJob = jdbc.queryForObject("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key)
                values (?, ?, 'graph_build', 'waiting', 'material', 987, ?, ?)
                returning id
                """, Long.class, Long.parseLong(owner.company.id()), caseId, UUID.randomUUID(), "cleanup/" + id);

        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(1));
        String graphDue = """
                select run_at <= now() from jobs
                where handover_id = ? and kind = 'graph_build' and target_type is null
                """;
        materialService.releaseReadyGraphRebuilds();
        assertFalse(jdbc.queryForObject(graphDue, Boolean.class, caseId));

        jdbc.update("update jobs set status = 'failed', finished_at = now() where id = ?", cleanupJob);
        jdbc.update("""
                update jobs set status = 'succeeded', finished_at = now()
                where handover_id = ? and kind = 'material_process'
                """, caseId);
        materialService.releaseReadyGraphRebuilds();
        assertFalse(jdbc.queryForObject(graphDue, Boolean.class, caseId));

        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where id = ?", cleanupJob);
        materialService.releaseReadyGraphRebuilds();
        assertTrue(jdbc.queryForObject(graphDue, Boolean.class, caseId));
    }

    @Test
    @DisplayName("API-024: 삭제 정리가 먼저 끝났어도 한 번은 접수한다")
    void finishCollectionAcceptsDeletionEvenAfterItsCleanupFinished() throws Exception {
        // 자료 삭제의 정리 작업은 바로 접수되므로 [수집 끝내기]를 누르기 전에 끝나 있을 수 있다
        long caseId = Long.parseLong(id);
        Long cleanupJob = jdbc.queryForObject("""
                insert into jobs (company_id, handover_id, kind, status, target_type, target_id, round_key, dedupe_key,
                                  finished_at)
                values (?, ?, 'graph_build', 'succeeded', 'material', 987, ?, ?, now())
                returning id
                """, Long.class, Long.parseLong(owner.company.id()), caseId, UUID.randomUUID(), "cleanup/" + id);

        finishCollection(path, writer, UUID.randomUUID()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(0));
        assertEquals(List.of(Long.toString(cleanupJob)), jdbc.queryForList("""
                select jsonb_array_elements_text(payload -> 'cleanupJobIds') from jobs
                where handover_id = ? and kind = 'graph_build' and target_type is null
                """, String.class, caseId));

        // 이미 회차에 넣은 삭제는 다시 처리하지 않는다
        jdbc.update("update jobs set status = 'succeeded', finished_at = now() where handover_id = ?", caseId);
        jdbc.update("update handovers set material_status = 'completed' where id = ?", caseId);
        finishCollection(path, writer, UUID.randomUUID())
                .andExpect(status().isConflict()).andExpect(code("NOTHING_TO_PROCESS"));
    }

    @Test
    @DisplayName("API-024: 로그인, 요청 헤더, 권한, 건 상태를 확인한다")
    void finishCollectionChecksHeaderAccessAndDraftingState() throws Exception {
        mvc.perform(post(path + "/collection/finish").header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnauthorized()).andExpect(code("UNAUTHENTICATED"));
        invalid(mvc.perform(post(path + "/collection/finish").cookie(writer)), "Idempotency-Key", "required");
        invalid(mvc.perform(post(path + "/collection/finish").cookie(writer).header("Idempotency-Key", "1-1-1-1-1")),
                "Idempotency-Key", "invalid_format");
        finishCollection(base + "/handovers/bad", writer, UUID.randomUUID())
                .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        Case other = newCase("active_predecessor");
        finishCollection(other.path(), writer, UUID.randomUUID())
                .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        finishCollection(path, cookie, UUID.randomUUID()).andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));
        Cookie successor = signup(link("b" + suffix + "@example.org"));
        finishCollection(path, successor, UUID.randomUUID())
                .andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));

        finishCollection(path, writer, UUID.randomUUID())
                .andExpect(status().isConflict()).andExpect(code("NOTHING_TO_PROCESS"));
        cases.review(owner, id, "approval_pending");
        finishCollection(path, writer, UUID.randomUUID())
                .andExpect(status().isConflict()).andExpect(code("APPROVAL_PENDING"));
        cases.review(owner, id, "approved");
        finishCollection(path, writer, UUID.randomUUID())
                .andExpect(status().isConflict()).andExpect(code("HANDOVER_NOT_DRAFTING"));
    }

    @Test
    @DisplayName("직접 작성으로 바꿔도 회차는 남고, 이전 작성자는 다시 요청할 수 없다")
    void directWritingKeepsTheRoundAndPreventsReplayByTheFormerWriter() throws Exception {
        Case other = newCase("active_predecessor");
        uploadTo(other.path(), other.writer(), UUID.randomUUID(), file("first.pdf", "1")).andExpect(status().isOk());
        UUID key = UUID.randomUUID();
        finishCollection(other.path(), other.writer(), key).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(1));

        directWrite(other.path());
        finishCollection(other.path(), other.writer(), key).andExpect(status().isNotFound())
                .andExpect(code("NOT_FOUND"));
        finishCollection(other.path(), cookie, key).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queuedCount").value(1));
        assertEquals(1L, jdbc.queryForObject("select count(*) from jobs where handover_id = ?",
                Long.class, Long.parseLong(other.id())));
    }

    @Test
    @DisplayName("409: 승인 요청과 겹치면 직접 작성으로 바꿀 수 없다")
    void directWriteRechecksDraftingAfterConcurrentApprovalRequest() throws Exception {
        long caseId = Long.parseLong(id);
        var directReachedLock = new CountDownLatch(1);
        var lock = mockingDetails(handoverRepository).getMockCreationSettings().getDefaultAnswer();

        try (var executor = Executors.newSingleThreadExecutor()) {
            var direct = transactions.execute(transaction -> {
                cases.review(owner, id, "approval_pending");
                doAnswer(invocation -> {
                    directReachedLock.countDown();
                    return lock.answer(invocation);
                }).when(handoverRepository).lockHandover(caseId);

                var request = executor.submit(() -> mvc.perform(post(path + "/direct-write").cookie(cookie)
                        .header("Idempotency-Key", UUID.randomUUID()))
                        .andExpect(status().isConflict())
                        .andExpect(code("APPROVAL_PENDING")));
                try {
                    assertTrue(directReachedLock.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return request;
            });
            assertNotNull(direct);
            direct.get(10, TimeUnit.SECONDS);
        }
        assertNull(jdbc.queryForObject("select direct_write_at from handovers where id = ?",
                OffsetDateTime.class, caseId));
        materials(path, writer).andExpect(status().isOk());
    }

    // ---- API-020 자료와 처리 상태 보기 ----

    @Test
    @DisplayName("API-020: 파일 정보와 처리 상태만 보여 준다")
    void listShowsFileInfoAndStatusOnly() throws Exception {
        // 자료가 없어도 빈 목록을 준다
        materials(path, writer).andExpect(status().isOk()).andExpect(content().json("""
                {"materialStatus":"collecting","usedBytes":0,"limitBytes":1073741824,"pendingCount":0,"items":[]}
                """, JsonCompareMode.STRICT));
        String first = field(upload(writer, UUID.randomUUID(), file("정산_2026-11.xlsx", "12345")),
                "/results/0/materialId");
        String second = field(upload(writer, UUID.randomUUID(), file("거래처.PDF", "123")), "/results/0/materialId");
        // 원본을 지운 자료도 목록에 남는다
        jdbc.update("""
                update handover_materials set status = 'succeeded', storage_path = null, original_deleted_at = now(),
                added_at = '2026-12-14T01:00:00Z' where id = ?""", Long.valueOf(first));
        jdbc.update("""
                update handover_materials set origin = 'google_drive', added_at = '2026-12-14T20:30:00Z'
                where id = ?""", Long.valueOf(second));
        // 내용 지문이나 저장 위치 같은 다른 칸이 섞이면 실패한다. 시각은 +09:00
        materials(path, writer).andExpect(status().isOk()).andExpect(content().json("""
                {"materialStatus":"collecting","usedBytes":8,"limitBytes":1073741824,"pendingCount":1,"items":[
                {"id":"%s","fileName":"정산_2026-11.xlsx","fileFormat":"xlsx","sizeBytes":5,"origin":"upload",
                "addedAt":"2026-12-14T10:00:00+09:00","status":"succeeded","failureCode":null,"originalDeleted":true},
                {"id":"%s","fileName":"거래처.PDF","fileFormat":"pdf","sizeBytes":3,"origin":"google_drive",
                "addedAt":"2026-12-15T05:30:00+09:00","status":"pending","failureCode":null,"originalDeleted":false}]}
                """.formatted(first, second), JsonCompareMode.STRICT));
    }

    @Test
    @DisplayName("API-020: 읽는 도중 파일이 올라와도 같은 시점의 값만 준다")
    void listUsesSameSnapshotWhenUploadCommits() throws Exception {
        long handoverId = Long.parseLong(id);
        jdbc.update("update handovers set material_status = 'completed' where id = ?", handoverId);

        var query = mockingDetails(materialRepository).getMockCreationSettings().getDefaultAnswer();
        try (var executor = Executors.newSingleThreadExecutor()) {
            doAnswer(invocation -> {
                var items = query.answer(invocation);
                // C가 목록을 읽는 도중 작성자의 업로드가 별도 트랜잭션에서 커밋된다.
                executor.submit(() -> {
                    upload(writer, UUID.randomUUID(), file("new.pdf", "new"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.results[0].outcome").value("accepted"));
                    return null;
                }).get(10, TimeUnit.SECONDS);
                return items;
            }).doAnswer(query).when(materialRepository).findByHandoverIdOrderById(handoverId);

            materials(path, cookie).andExpect(status().isOk())
                    .andExpect(jsonPath("$.materialStatus").value("completed"))
                    .andExpect(jsonPath("$.usedBytes").value(0))
                    .andExpect(jsonPath("$.pendingCount").value(0))
                    .andExpect(jsonPath("$.items").isEmpty());

            materials(path, cookie).andExpect(status().isOk())
                    .andExpect(jsonPath("$.materialStatus").value("collecting"))
                    .andExpect(jsonPath("$.usedBytes").value(3))
                    .andExpect(jsonPath("$.pendingCount").value(1))
                    .andExpect(jsonPath("$.items[0].fileName").value("new.pdf"));
        }
    }

    @Test
    @DisplayName("API-020: 실패한 파일에만 실패 코드가 나온다")
    void listMarksOnlyFailedFile() throws Exception {
        material("a.pdf", "succeeded", null);
        material("b.pdf", "failed", "PARSE_FAILED");
        material("c.pdf", "succeeded", null);
        jdbc.update("update handovers set material_status = 'failed' where id = ?", Long.valueOf(id));
        materials(path, writer).andExpect(status().isOk())
                .andExpect(jsonPath("$.materialStatus").value("failed"))
                .andExpect(jsonPath("$.pendingCount").value(0))
                .andExpect(jsonPath("$.items[*].fileName").value(Matchers.contains("a.pdf", "b.pdf", "c.pdf")))
                .andExpect(jsonPath("$.items[*].status").value(Matchers.contains("succeeded", "failed", "succeeded")))
                .andExpect(jsonPath("$.items[*].failureCode").value(Matchers.contains(null, "PARSE_FAILED", null)));
    }

    @Test
    @DisplayName("API-020: 직접 작성으로 바꾸기 전에도 C는 단계별 상태를 본다")
    void supervisorSeesEachStageBeforeDirectWrite() throws Exception {
        List<String> stages = List.of("pending", "extracting", "masking", "indexing", "graph_extracting", "succeeded");
        for (String stage : stages) material(stage + ".pdf", stage, null);
        jdbc.update("update handovers set material_status = 'processing' where id = ?", Long.valueOf(id));
        materials(path, cookie).andExpect(status().isOk())
                .andExpect(jsonPath("$.materialStatus").value("processing"))
                .andExpect(jsonPath("$.items[*].status").value(Matchers.contains(stages.toArray())))
                // 처리 중인 파일은 빼고 '처리 전'만 센다
                .andExpect(jsonPath("$.pendingCount").value(1));
    }

    @Test
    @DisplayName("API-020: 자기가 맡은 건의 자료만 볼 수 있다")
    void listFollowsAccess() throws Exception {
        material("a.pdf", "succeeded", null);
        mvc.perform(get(path + "/materials")).andExpect(status().isUnauthorized()).andExpect(code("UNAUTHENTICATED"));
        for (String wrong : List.of("abc", "0", "999999999", "99999999999999999999"))
            materials(base + "/handovers/" + wrong, writer)
                    .andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        // 같은 회사라도 다른 건의 작성자에게는 건을 숨긴다
        Case other = newCase("active_predecessor");
        materials(path, other.writer()).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        materials(other.path(), writer).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        // C는 자기 건만 본다. 회사 관리자(D)도 그 건의 C가 아니면 볼 수 없다
        Member another = accounts.create("c" + suffix + "@example.org", owner.company, "test");
        another.grant("supervisor");
        members.save(another);
        Cookie anotherCookie = mvc.perform(post(base + "/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", another.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
        materials(path, anotherCookie).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        String anotherPath = base + "/handovers/" + field(mvc.perform(post(base + "/handovers").cookie(anotherCookie)
                        .contentType("application/json").header("Idempotency-Key", UUID.randomUUID()).content("""
                                {"questions":[{"sectionName":"업무","text":"절차","required":true}],
                                "writer":{"email":"p%s@example.org","role":"predecessor"},
                                "successor":{"email":"q%s@example.org"}}
                                """.formatted(suffix, suffix)))
                .andExpect(status().isCreated()), "/handover/id");
        materials(anotherPath, anotherCookie).andExpect(status().isOk());
        materials(anotherPath, cookie).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        // 다른 건의 자료는 섞이지 않는다
        materials(other.path(), other.writer()).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        // 직접 작성으로 바뀌면 A·A'는 볼 수 없고 C는 계속 본다
        directWrite(path);
        directWrite(other.path());
        materials(path, writer).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        materials(other.path(), other.writer()).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
        materials(path, cookie).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test
    @DisplayName("API-020: 작성자와 C는 건이 종료될 때까지 볼 수 있고, 후임자는 볼 수 없다")
    void listStaysReadableUntilCaseCloses() throws Exception {
        material("a.pdf", "succeeded", null);
        Cookie successor = signup(link("b" + suffix + "@example.org"));
        materials(path, successor).andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));
        for (String next : List.of("approval_pending", "approved")) {
            cases.review(owner, id, next);
            for (Cookie who : List.of(writer, cookie))
                materials(path, who).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
        }
        // 공개된 뒤에도 B는 자료를 볼 수 없다
        materials(path, successor).andExpect(status().isForbidden()).andExpect(code("FORBIDDEN"));
        jdbc.update("update handovers set close_due_at = ? where id = ?",
                OffsetDateTime.now().minusSeconds(1), Long.valueOf(id));
        for (Cookie who : List.of(writer, cookie, successor))
            materials(path, who).andExpect(status().isNotFound()).andExpect(code("NOT_FOUND"));
    }
}
