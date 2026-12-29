package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** API-059 운영 지표: 응답 모양과 권한. 계산은 MetricsRepositoryIntegrationTest에서 확인한다 */
@SpringBootTest(
        properties = {"nagalge.admin.email=root@example.org", "nagalge.admin.password=local-test"})
@AutoConfigureMockMvc
@Transactional
class MetricsIntegrationTest {
    private static final String URL = "/api/v1/admin/metrics";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountService accountService;
    @Autowired AccountRepository accountRepository;
    @Autowired CompanyRepository companyRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setup() {
        jdbc.execute("truncate handover_metrics, handovers cascade");
    }

    private Cookie login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk()).andReturn().getResponse().getCookie("nagalge_session");
    }

    private JsonNode metrics() throws Exception {
        return json.readTree(mvc.perform(get(URL).cookie(login("root@example.org", "local-test")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    @DisplayName("200: 값이 없어도 지표 7개를 모두 null로 준다")
    void returnsEveryKeyWithoutData() throws Exception {
        JsonNode body = metrics();

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("approvalRate", "avgWritingDays", "avgRejections",
                "betabotResolutionRate", "betabotAccuracy", "betabotP90Ms", "inquiryAnswerRate", "computedAt");
        body.propertyStream().filter(entry -> !entry.getKey().equals("computedAt"))
                .forEach(entry -> assertThat(entry.getValue().isNull()).as(entry.getKey()).isTrue());
        assertThat(OffsetDateTime.parse(body.get("computedAt").asString()).getOffset())
                .isEqualTo(ZoneOffset.ofHours(9));
    }

    @Test
    @DisplayName("200: 생성한 건 10개 중 6개가 승인되면 승인율은 0.6이다")
    void returnsApprovalRate() throws Exception {
        long company = Long.parseLong(companyRepository.saveAndFlush(new Member.Company("회사")).id());
        jdbc.update("""
                insert into handovers (company_id, request_key, status, material_status, opened_at, first_approved_at)
                select ?, gen_random_uuid(), 'drafting', 'collecting', now(), case when n <= 6 then now() end
                from generate_series(1, 10) n
                """, company);

        JsonNode body = metrics();

        assertThat(body.get("approvalRate").asDouble()).isEqualTo(0.6);
        assertThat(body.get("avgRejections").asDouble()).isZero();
        assertThat(body.get("betabotP90Ms").isNull()).isTrue();
    }

    @Test
    @DisplayName("401: 로그인 안 함, 403: 회사 관리자")
    void rejectsOthers() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.businessCode").value("UNAUTHENTICATED"));

        String email = "admin" + UUID.randomUUID() + "@example.org";
        Member admin = accountService.create(email, companyRepository.save(new Member.Company("회사")), "test");
        admin.grant("company_admin");
        accountRepository.saveAndFlush(admin);
        mvc.perform(get(URL).cookie(login(email, "test"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.businessCode").value("FORBIDDEN"));
    }
}
