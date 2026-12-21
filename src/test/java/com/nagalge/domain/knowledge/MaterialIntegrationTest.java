package com.nagalge.domain.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.*;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.handover.service.HandoverService;
import com.nagalge.domain.notification.entity.Notification;
import com.nagalge.domain.notification.service.MailSender;
import com.nagalge.domain.notification.service.NotificationService;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class MaterialIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository members;
    @Autowired CompanyRepository companies;
    @Autowired NotificationService notifications;
    @Autowired HandoverService cases;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean MailSender mail;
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

    // MockMvc는 Tomcat을 거치지 않으므로 Tomcat 제한(server.tomcat)은 실제 HTTP로 본다
    @Test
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
    void onlyDraftingAcceptsFiles() throws Exception {
        cases.review(owner, id, "approval_pending");
        upload(writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isConflict()).andExpect(code("APPROVAL_PENDING"));
        cases.review(owner, id, "approved");
        upload(writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(status().isConflict()).andExpect(code("HANDOVER_NOT_DRAFTING"));
    }

    @Test
    void requiresLogin() throws Exception {
        mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a"))
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnauthorized()).andExpect(code("UNAUTHENTICATED"));
    }

    @Test
    void invalidInputTellsFieldAndReason() throws Exception {
        invalid(mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a")).cookie(writer)),
                "Idempotency-Key", "required");
        invalid(mvc.perform(multipart(path + "/materials").file(file("a.pdf", "a")).cookie(writer)
                .header("Idempotency-Key", "abc")), "Idempotency-Key", "invalid_format");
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
    void docsShowReplacesMaterialIdInBody() throws Exception {
        String post = "$.paths['/api/v1/handovers/{handoverId}/materials'].post";
        String form = post + ".requestBody.content['multipart/form-data'].schema.properties";
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(form + ".files.type").value("array"))
                .andExpect(jsonPath(form + ".replacesMaterialId.type").value("string"))
                .andExpect(jsonPath(post + ".parameters[?(@.name == 'replacesMaterialId')]").isEmpty());
    }

    @Test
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
}
