package com.nagalge.domain.handover;

import static org.junit.jupiter.api.Assertions.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.handover.service.RetentionService;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

// JOB-14 보존 기간 삭제 쿼리. 테스트마다 되돌린다
@SpringBootTest
@Transactional
class RetentionServiceIntegrationTest {
    @Autowired CompanyRepository companyRepository;
    @Autowired RetentionService retentionService;
    @Autowired JdbcTemplate jdbc;
    private Long company;
    private Long otherCompany;

    @BeforeEach
    void setup() {
        company = Long.valueOf(companyRepository.saveAndFlush(new Member.Company("회사")).id());
        otherCompany = Long.valueOf(companyRepository.saveAndFlush(new Member.Company("다른 회사")).id());
    }

    private void insertAudits(Long companyId, String age, int count) {
        jdbc.update("""
                insert into audit_logs (company_id, action, request_key, occurred_at)
                select ?, 'edited', gen_random_uuid(), now() - ?::interval from generate_series(1, ?)
                """, companyId, age, count);
    }

    // 건 번호에는 외래 키가 없다. 다른 테스트의 건과 겹치지 않게 음수를 쓴다
    private void insertMetrics(Long companyId, String age, int count) {
        jdbc.update("""
                insert into handover_metrics (company_id, handover_id, opened_at, closed_at)
                select ?, (select least(coalesce(min(handover_id), 0), 0) from handover_metrics) - n,
                       now() - interval '3 years', now() - ?::interval
                from generate_series(1, ?) n
                """, companyId, age, count);
    }

    private int count(String table, Long companyId) {
        return jdbc.queryForObject("select count(*) from " + table + " where company_id = ?",
                Integer.class, companyId);
    }

    @Test
    @DisplayName("1년 지난 감사 기록만, 고른 회사에서만 지운다")
    void deletesOnlyExpiredAuditsOfCompany() {
        insertAudits(company, "1 year", 1);
        insertAudits(company, "2 years", 1);
        insertAudits(company, "364 days", 1);
        insertAudits(otherCompany, "2 years", 1);

        assertTrue(retentionService.findCompanyIdsWithExpiredAudits().contains(company));
        assertEquals(2, retentionService.deleteExpiredAudits(company));

        assertEquals(1, count("audit_logs", company));
        assertEquals(1, count("audit_logs", otherCompany));
        assertFalse(retentionService.findCompanyIdsWithExpiredAudits().contains(company));
        assertEquals(0, retentionService.deleteExpiredAudits(company));
    }

    @Test
    @DisplayName("종료한 지 1년 지난 지표만, 고른 회사에서만 지운다")
    void deletesOnlyExpiredMetricsOfCompany() {
        insertMetrics(company, "1 year", 1);
        insertMetrics(company, "2 years", 1);
        insertMetrics(company, "364 days", 1);
        insertMetrics(otherCompany, "2 years", 1);

        assertTrue(retentionService.findCompanyIdsWithExpiredMetrics().contains(company));
        assertEquals(2, retentionService.deleteExpiredMetrics(company));

        assertEquals(1, count("handover_metrics", company));
        assertEquals(1, count("handover_metrics", otherCompany));
        assertFalse(retentionService.findCompanyIdsWithExpiredMetrics().contains(company));
        assertEquals(0, retentionService.deleteExpiredMetrics(company));
    }

    @Test
    @DisplayName("한 번에 1,000건까지만 지우고 나머지는 다음 묶음에서 지운다")
    void deletesInBatches() {
        insertAudits(company, "2 years", 1001);
        insertMetrics(company, "2 years", 1001);

        assertEquals(1000, retentionService.deleteExpiredAudits(company));
        assertEquals(1, retentionService.deleteExpiredAudits(company));
        assertEquals(1000, retentionService.deleteExpiredMetrics(company));
        assertEquals(1, retentionService.deleteExpiredMetrics(company));
    }
}
