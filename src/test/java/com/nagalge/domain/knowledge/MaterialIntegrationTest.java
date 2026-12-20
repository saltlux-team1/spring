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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

@SpringBootTest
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

    private ResultActions upload(Cookie who, UUID key, MockMultipartFile... files) throws Exception {
        MockMultipartHttpServletRequestBuilder req = multipart(path + "/materials");
        for (var f : files) req.file(f);
        return mvc.perform(req.cookie(who).header("Idempotency-Key", key));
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
        upload(writer, key, file("다른.pdf", "z")).andExpect(status().isConflict());
        upload(writer, UUID.randomUUID(), file("보고서.pdf", "a"))
                .andExpect(jsonPath("$.results[0].reason").value("duplicate"));
        // C는 전환 전에는 올릴 수 없다
        upload(cookie, UUID.randomUUID(), file("c.pdf", "c")).andExpect(status().isForbidden());
        Cookie successor = signup(link("b" + suffix + "@example.org"));
        upload(successor, UUID.randomUUID(), file("s.pdf", "s")).andExpect(status().isForbidden());
        mvc.perform(multipart(base + "/handovers/999999999/materials").file(file("x.pdf", "x")).cookie(writer)
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isNotFound());
        mvc.perform(multipart(path + "/materials").cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnprocessableContent());
        // 직접 작성으로 바꾸면 C가 쓰고 A는 못 올린다
        mvc.perform(post(path + "/direct-write").cookie(cookie).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk());
        upload(writer, UUID.randomUUID(), file("w.pdf", "w")).andExpect(status().isForbidden());
        upload(cookie, UUID.randomUUID(), file("c.pdf", "c")).andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"));
    }

    @Test
    void replaceFailedMaterial() throws Exception {
        String material = field(upload(writer, UUID.randomUUID(), file("a.docx", "hello")), "/results/0/materialId");
        var replace = multipart(path + "/materials").file(file("a2.docx", "fixed")).param("replacesMaterialId", material);
        // 실패한 자료만 바꿀 수 있다
        mvc.perform(replace.cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(jsonPath("$.businessCode").value("NOT_RETRYABLE"));
        jdbc.update("update handover_materials set status = 'failed', failure_code = 'PARSE_FAILED' where id = ?",
                Long.valueOf(material));
        jdbc.update("update handovers set material_status = 'failed' where id = ?", Long.valueOf(id));
        String added = field(mvc.perform(multipart(path + "/materials").file(file("a2.docx", "fixed"))
                        .param("replacesMaterialId", material).cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("accepted"))
                .andExpect(jsonPath("$.usedBytes").value(10)), "/results/0/materialId");
        assertEquals(Long.valueOf(material), jdbc.queryForObject(
                "select replaces_material_id from handover_materials where id = ?", Long.class, Long.valueOf(added)));
        assertEquals("collecting", jdbc.queryForObject(
                "select material_status from handovers where id = ?", String.class, Long.valueOf(id)));
        // 파일 두 개와 함께 바꿀 대상을 주면 안 된다
        mvc.perform(multipart(path + "/materials").file(file("b.pdf", "b")).file(file("c.pdf", "c"))
                        .param("replacesMaterialId", material).cookie(writer).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnprocessableContent());
        // 1GB를 넘으면 받지 않는다
        jdbc.update("update handovers set material_total_bytes = 1073741824 where id = ?", Long.valueOf(id));
        upload(writer, UUID.randomUUID(), file("d.pdf", "d"))
                .andExpect(jsonPath("$.results[0].reason").value("capacity_exceeded"));
    }

    @Test
    void approvalPendingBlocksWriting() throws Exception {
        cases.review(owner, id, "approval_pending");
        upload(writer, UUID.randomUUID(), file("a.pdf", "a"))
                .andExpect(jsonPath("$.businessCode").value("APPROVAL_PENDING"));
    }
}
