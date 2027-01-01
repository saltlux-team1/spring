package com.nagalge.domain.document;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.document.service.file.WordDocumentWriter;
import jakarta.servlet.http.Cookie;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/* API-040 인수인계서만 받기. 만든 파일을 다시 열어 내용을 확인한다 */
@SpringBootTest
@AutoConfigureMockMvc
class DocumentDownloadIntegrationTest {

    private static final String CONTENT = """
            {"sections": [{"name": "업무 개요", "items": [
                {"questionId": "1", "text": "정산 주기", "required": true, "content": "%s", "sourceType": "material",
                 "materialValue": null, "sources": [
                    {"chunkId": "7003", "target": "content", "fileName": "단가표.xlsx", "location": "5행",
                     "fileDatedAt": "2026-11-02T20:00:00Z"}]},
                {"questionId": "2", "text": "거래처 단가", "required": true, "content": "1,300원", "sourceType": "member",
                 "materialValue": "1,200원", "sources": []},
                {"questionId": "3", "text": "참고 사항", "required": false, "content": "", "sourceType": null,
                 "materialValue": null, "sources": []}
            ]}], "qaPairs": []}
            """;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accountService;
    @Autowired CompanyRepository companyRepository;
    @MockitoSpyBean WordDocumentWriter wordDocumentWriter;

    private Member.Company company;
    private Member supervisor;
    private Member writer;
    private Member successor;

    @BeforeEach
    void setup() {
        company = companyRepository.save(new Member.Company("회사"));
        supervisor = createMember(company);
        writer = createMember(company);
        successor = createMember(company);
        jdbc.update("update members set is_supervisor = true where id = ?", toId(supervisor));
    }

    @Test
    @DisplayName("200: PDF로 받으면 한글과 기호가 보이고 자료 쪽 값은 없다")
    void downloadsPdf() throws Exception {
        long handover = createPublished(false, "매월 말일 ㈜한빛 ① 甲");

        MockHttpServletResponse response = download(successor, handover, "pdf")
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("Access-Control-Expose-Headers", "Content-Disposition"))
                .andReturn().getResponse();

        assertEquals("인수인계서_v1.pdf", readFileName(response));
        // 글꼴에 없는 한자는 □로 바뀐다
        checkContent(readPdf(response.getContentAsByteArray()), "매월 말일 ㈜한빛 ① □");
    }

    @Test
    @DisplayName("200: Word로 받으면 줄바꿈과 내용이 그대로다")
    void downloadsWord() throws Exception {
        long handover = createPublished(false, "매월 말일\\n둘째 줄 甲");

        byte[] file = download(successor, handover, "docx")
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        checkContent(readWord(file), "매월 말일\n둘째 줄 甲");
    }

    @Test
    @DisplayName("200: Excel로 받으면 문항이 한 줄씩이고 수식처럼 쓴 답도 글자로 남는다")
    void downloadsExcel() throws Exception {
        long handover = createPublished(false, "=1+1");

        byte[] file = download(successor, handover, "xlsx")
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            XSSFSheet sheet = workbook.getSheetAt(0);
            assertEquals("버전 1 · 최초 승인일 2026-12-20", sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals("업무 개요", sheet.getRow(3).getCell(0).getStringCellValue());
            assertEquals("정산 주기", sheet.getRow(3).getCell(1).getStringCellValue());
            assertEquals("=1+1", sheet.getRow(3).getCell(2).getStringCellValue());
            assertEquals("(작성하지 않음)", sheet.getRow(5).getCell(2).getStringCellValue());
            assertEquals(5, sheet.getLastRowNum());
        }
    }

    @Test
    @DisplayName("200: 새 버전이 있으면 최신 버전을 받고 파일 이름의 버전도 바뀐다")
    void downloadsLatestVersion() throws Exception {
        long handover = createPublished(false, "매월 말일");
        addSecondVersion(handover);

        MockHttpServletResponse response = download(successor, handover, "docx")
                .andExpect(status().isOk())
                .andReturn().getResponse();

        assertEquals("인수인계서_v2.docx", readFileName(response));
    }

    @Test
    @DisplayName("403: A와 C는 내려받을 수 없고, 공개 전이어도 같다")
    void rejectsOtherRoles() throws Exception {
        long published = createPublished(false, "매월 말일");
        long pending = createHandover("approval_pending", false);

        for (Member member : List.of(writer, supervisor)) {
            expectError(download(member, published, "pdf"), 403, "FORBIDDEN");
            expectError(download(member, pending, "pdf"), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("404: 이 건의 사람이 아니거나 직접 작성 전환으로 접근을 잃은 A. 형식이 틀려도 404가 먼저다")
    void hidesFromOutsiders() throws Exception {
        long published = createPublished(false, "매월 말일");
        Member sameCompany = createMember(company);
        Member otherCompany = createMember(companyRepository.save(new Member.Company("다른 회사")));

        for (Member outsider : List.of(sameCompany, otherCompany)) {
            expectError(download(outsider, published, "pdf"), 404, "NOT_FOUND");
            expectError(download(outsider, published, "hwp"), 404, "NOT_FOUND");
        }
        expectError(download(writer, createPublished(true, "매월 말일"), "pdf"), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("404: 종료 기한이 지났거나 종료된 건, 없는 건, 틀린 ID")
    void hidesClosedOrMissing() throws Exception {
        long overdue = createPublished(false, "매월 말일");
        jdbc.update("update handovers set close_due_at = now() - interval '1 second' where id = ?", overdue);
        expectError(download(successor, overdue, "pdf"), 404, "NOT_FOUND");

        long closed = createPublished(false, "매월 말일");
        jdbc.update("update handovers set status = 'closed' where id = ?", closed);
        expectError(download(successor, closed, "pdf"), 404, "NOT_FOUND");

        expectError(download(successor, Long.MAX_VALUE, "pdf"), 404, "NOT_FOUND");
        expectError(send(login(successor), "abc", "pdf"), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("409: 공개 전이면 B도 내려받을 수 없다")
    void rejectsBeforePublished() throws Exception {
        long pending = createHandover("approval_pending", false);

        expectError(download(successor, pending, "pdf"), 409, "NOT_PUBLISHED");
    }

    @Test
    @DisplayName("422: PDF, Word, Excel이 아니거나 형식을 보내지 않음")
    void rejectsUnsupportedFormat() throws Exception {
        long handover = createPublished(false, "매월 말일");

        for (String format : new String[] {"hwp", "PDF", "", null}) {
            expectError(download(successor, handover, format), 422, "UNSUPPORTED_DOWNLOAD_FORMAT");
        }
    }

    @Test
    @DisplayName("503: 파일을 만들다 실패하면 파일 대신 오류를 준다")
    void reportsGenerationFailure() throws Exception {
        long handover = createPublished(false, "매월 말일");
        doThrow(new IOException("test")).when(wordDocumentWriter).write(any());

        expectError(download(successor, handover, "docx"), 503, "FILE_GENERATION_FAILED");
    }

    @Test
    @DisplayName("401: 로그인하지 않음")
    void rejectsAnonymous() throws Exception {
        long handover = createPublished(false, "매월 말일");

        expectError(send(null, String.valueOf(handover), "pdf"), 401, "UNAUTHENTICATED");
    }

    // ---- 요청과 확인 ----

    private ResultActions download(Member member, long handoverId, String format) throws Exception {

        return send(login(member), String.valueOf(handoverId), format);
    }

    private ResultActions send(Cookie session, String handoverId, String format) throws Exception {
        MockHttpServletRequestBuilder call = get("/api/v1/handovers/{handoverId}/document/file", handoverId);
        if (format != null) call.param("format", format);
        if (session != null) call.cookie(session);

        return mvc.perform(call);
    }

    private static void checkContent(String text, String answer) {
        for (String expected : List.of("인수인계서", "버전 1 · 최초 승인일 2026-12-20", "업무 개요", "정산 주기",
                answer, "거래처 단가", "1,300원", "참고 사항", "(작성하지 않음)")) {
            assertTrue(text.contains(expected), () -> expected + " 없음: " + text);
        }
        assertFalse(text.contains("1,200원"));
        assertFalse(text.contains("단가표.xlsx"));
    }

    private static String readFileName(MockHttpServletResponse response) {

        return ContentDisposition.parse(response.getHeader("Content-Disposition")).getFilename();
    }

    private static String readPdf(byte[] file) throws IOException {
        try (PdfReader reader = new PdfReader(file)) {

            return new PdfTextExtractor(reader).getTextFromPage(1);
        }
    }

    private static String readWord(byte[] file) throws IOException {
        try (XWPFWordExtractor extractor =
                     new XWPFWordExtractor(new XWPFDocument(new ByteArrayInputStream(file)))) {

            return extractor.getText();
        }
    }

    private static void expectError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.businessCode").value(code));
    }

    // ---- 테스트 데이터 ----

    private static long toId(Member member) {

        return Long.parseLong(member.id());
    }

    private Member createMember(Member.Company of) {

        return accountService.create("document-" + UUID.randomUUID() + "@example.org", of, "test");
    }

    private Cookie login(Member member) throws Exception {

        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", member.email, "password", "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    /* 승인본 v1이 있는 공개된 건 */
    private long createPublished(boolean direct, String answer) {
        long handover = createHandover("approved", direct);
        Member requester = direct ? supervisor : writer;

        long request = jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by,
                    decided_by, decided_at)
                values (?, ?, 1, ?::jsonb, 'approved', ?, ?, now()) returning id
                """, Long.class, Long.parseLong(company.id()), handover, CONTENT.formatted(answer),
                toId(requester), toId(supervisor));
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                select company_id, handover_id, 1, id, content from approval_requests where id = ?
                """, request);

        return handover;
    }

    /* direct 면 상급자가 직접 작성으로 전환해 작성자 권한이 끝난 상태 */
    private long createHandover(String status, boolean direct) {
        boolean approved = status.equals("approved");
        long id = jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, direct_write_at,
                    first_approved_at, close_due_at)
                values (?, gen_random_uuid(), ?, 'completed', case when ? then now() end,
                    case when ? then timestamptz '2026-12-20 10:00+09' end,
                    case when ? then timestamptz '2099-01-20 10:00+09' end) returning id
                """, Long.class, Long.parseLong(company.id()), status, direct, approved, approved);

        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role)
                values (?, ?, ?, 'supervisor')
                """, Long.parseLong(company.id()), id, toId(supervisor));
        join(id, writer, "predecessor");
        join(id, successor, "successor");

        if (direct) {
            jdbc.update("""
                    update handover_access set ended_at = now(), end_reason = 'direct_write'
                     where handover_id = ? and member_id = ?
                    """, id, toId(writer));
        }

        return id;
    }

    private void join(long handoverId, Member member, String role) {
        long invitation = jdbc.queryForObject("""
                insert into invitations (company_id, handover_id, role, email, status, token_hash, invited_by,
                    sent_at, expires_at, accepted_at, accepted_member_id)
                values (?, ?, ?, ?, 'accepted', ?, ?, now(), now() + interval '24 hours', now(), ?) returning id
                """, Long.class, Long.parseLong(company.id()), handoverId, role, member.email,
                UUID.randomUUID().toString(), toId(supervisor), toId(member));
        jdbc.update("""
                insert into handover_access (company_id, handover_id, member_id, role, invitation_id)
                values (?, ?, ?, ?, ?)
                """, Long.parseLong(company.id()), handoverId, toId(member), role, invitation);
    }

    /* v2부터는 답변을 마친 문의에서만 생긴다 (handover_documents_origin) */
    private void addSecondVersion(long handoverId) {
        long message = jdbc.queryForObject("""
                insert into betabot_messages (company_id, handover_id, member_id, document_id, client_question_id,
                    question, result)
                select company_id, handover_id, ?, id, gen_random_uuid(), '정산일이 바뀌었나요?', 'unknown'
                  from handover_documents where handover_id = ? returning id
                """, Long.class, toId(successor), handoverId);
        long inquiry = jdbc.queryForObject("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status, answer,
                    answered_by, answered_at)
                values (?, ?, ?, ?, '정산일이 바뀌었나요?', 'answered', '매월 25일이에요.', ?, now()) returning id
                """, Long.class, Long.parseLong(company.id()), handoverId, message, toId(successor), toId(supervisor));
        jdbc.update("""
                insert into handover_documents (company_id, handover_id, version_no, inquiry_id, content)
                values (?, ?, 2, ?, ?::jsonb)
                """, Long.parseLong(company.id()), handoverId, inquiry, CONTENT.formatted("매월 25일"));
    }
}
