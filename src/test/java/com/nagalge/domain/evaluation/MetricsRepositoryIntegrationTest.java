package com.nagalge.domain.evaluation;

import static org.assertj.core.api.Assertions.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.account.service.AccountService;
import com.nagalge.domain.evaluation.repository.MetricsRepository;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** API-059 지표 계산. 모든 건을 세므로 다른 테스트의 건을 비우고 시작하고, 테스트마다 되돌린다 */
@SpringBootTest
@Transactional
class MetricsRepositoryIntegrationTest {
    @Autowired MetricsRepository metricsRepository;
    @Autowired AccountService accountService;
    @Autowired CompanyRepository companyRepository;
    @Autowired JdbcTemplate jdbc;
    private long company;
    private long member;

    @BeforeEach
    void setup() {
        jdbc.execute("truncate handover_metrics, handovers cascade");
        Member owner = accountService.create("c" + UUID.randomUUID() + "@example.org",
                companyRepository.save(new Member.Company("회사")), "test");
        accountService.find(owner.email);   // 저장을 내려보낸다
        company = Long.parseLong(owner.company.id());
        member = Long.parseLong(owner.id());
    }

    // approvedAfterDays가 null이면 승인 전
    private long handover(Integer approvedAfterDays, boolean evaluation) {
        return jdbc.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status, is_evaluation,
                                       opened_at, first_approved_at)
                values (?, gen_random_uuid(), ?, 'collecting', ?, timestamptz '2026-12-01 00:00+09',
                        timestamptz '2026-12-01 00:00+09' + ? * interval '1 day') returning id
                """, Long.class, company, approvedAfterDays == null ? "drafting" : "approved", evaluation,
                approvedAfterDays);
    }

    private long request(long handover, int no, String status) {
        return jdbc.queryForObject("""
                insert into approval_requests (company_id, handover_id, request_no, content, status, requested_by)
                values (?, ?, ?, '{}', ?, ?) returning id
                """, Long.class, company, handover, no, status, member);
    }

    private long document(long handover, int requestNo) {
        return jdbc.queryForObject("""
                insert into handover_documents (company_id, handover_id, version_no, approval_request_id, content)
                values (?, ?, 1, ?, '{}') returning id
                """, Long.class, company, handover, request(handover, requestNo, "approved"));
    }

    private long message(long handover, long document, String result, Integer responseMs) {
        return jdbc.queryForObject("""
                insert into betabot_messages (company_id, handover_id, member_id, document_id, client_question_id,
                                              question, result, response_ms)
                values (?, ?, ?, ?, gen_random_uuid(), '질문', ?, ?) returning id
                """, Long.class, company, handover, member, document, result, responseMs);
    }

    private void inquiry(long handover, long message, boolean answered) {
        jdbc.update("""
                insert into inquiries (company_id, handover_id, message_id, sender_id, content, status,
                                       answered_by, answered_at)
                values (?, ?, ?, ?, '문의', ?, ?, case when ? then now() end)
                """, company, handover, message, member, answered ? "answered" : "waiting",
                answered ? member : null, answered);
    }

    private void closed(long handover, Integer approvedAfterDays, int rejections, int answered, int unknown,
                        String responseMs, int inquiries, int inquiriesAnswered) {
        jdbc.update("""
                insert into handover_metrics (company_id, handover_id, opened_at, first_approved_at, closed_at,
                                              rejection_count, answered_count, unknown_count, response_ms,
                                              inquiry_count, inquiry_answered_count)
                values (?, ?, timestamptz '2026-12-01 00:00+09',
                        timestamptz '2026-12-01 00:00+09' + ? * interval '1 day', now(),
                        ?, ?, ?, ?::integer[], ?, ?)
                """, company, handover, approvedAfterDays, rejections, answered, unknown, responseMs,
                inquiries, inquiriesAnswered);
    }

    private long run(String purpose, String mode, String status, String finishedAt) {
        return jdbc.queryForObject("""
                insert into eval_runs (handover_id, purpose, search_mode, status, langsmith_url, started_by, finished_at)
                values ((select id from handovers where is_evaluation), ?, ?, ?, 'https://example.org', ?,
                        ?::timestamptz) returning id
                """, Long.class, purpose, mode, status, member, finishedAt);
    }

    private void result(long run, String mode, String question, String result, Integer score) {
        jdbc.update("""
                insert into eval_results (run_id, search_mode, question, expected_answer, result, score)
                values (?, ?, ?, '답', ?, ?)
                """, run, mode, question, result, score);
    }

    @Test
    @DisplayName("셀 것이 없으면 0이 아니라 null이다")
    void returnsNullWithoutData() {
        var totals = metricsRepository.findHandoverTotals();

        assertThat(totals.getApprovalRate()).isNull();
        assertThat(totals.getAvgWritingDays()).isNull();
        assertThat(totals.getAvgRejections()).isNull();
        assertThat(totals.getBetabotResolutionRate()).isNull();
        assertThat(totals.getBetabotP90Ms()).isNull();
        assertThat(totals.getInquiryAnswerRate()).isNull();
        assertThat(metricsRepository.findLatestTestAccuracy()).isNull();
    }

    @Test
    @DisplayName("승인된 건이 없으면 승인율은 0이고 승인된 건으로 내는 평균은 null이다")
    void returnsZeroRateWithoutApproval() {
        request(handover(null, false), 1, "rejected");

        var totals = metricsRepository.findHandoverTotals();

        assertThat(totals.getApprovalRate()).isZero();
        assertThat(totals.getAvgWritingDays()).isNull();
        assertThat(totals.getAvgRejections()).isNull();
    }

    @Test
    @DisplayName("진행 중인 건과 종료된 건을 합쳐 계산한다")
    void combinesLiveAndClosedHandovers() {
        long live = handover(4, false);
        request(live, 1, "rejected");
        long document = document(live, 2);
        message(live, document, "answered", 100);
        message(live, document, "out_of_scope", 200);   // 해결률에서는 빼고 응답 시간에는 넣는다
        message(live, document, "error", null);
        inquiry(live, message(live, document, "unknown", 300), true);
        inquiry(live, message(live, document, "unknown", 400), false);
        request(handover(null, false), 1, "rejected");   // 승인 전 건의 반려는 평균에 넣지 않는다
        closed(-1, 10, 3, 5, 1, "{500,600,700,800,900,1000}", 2, 2);
        closed(-2, null, 7, 0, 0, "{}", 0, 0);

        var totals = metricsRepository.findHandoverTotals();

        assertThat(totals.getApprovalRate()).isEqualTo(0.5);
        assertThat(totals.getAvgWritingDays()).isCloseTo(7.0, within(1e-9));
        assertThat(totals.getAvgRejections()).isEqualTo(2.0);
        assertThat(totals.getBetabotResolutionRate()).isCloseTo(6.0 / 9, within(1e-9));
        assertThat(totals.getBetabotP90Ms()).isEqualTo(900);
        assertThat(totals.getInquiryAnswerRate()).isEqualTo(0.75);
    }

    @Test
    @DisplayName("종료했지만 아직 지우지 않은 건은 남긴 숫자로 한 번만 센다")
    void countsClosedHandoverOnce() {
        long closing = handover(2, false);
        long document = document(closing, 1);
        inquiry(closing, message(closing, document, "unknown", 100), false);
        closed(closing, 2, 0, 0, 1, "{100}", 1, 0);
        handover(null, false);
        closed(-1, 2, 0, 1, 0, "{50}", 1, 1);

        var totals = metricsRepository.findHandoverTotals();

        assertThat(totals.getApprovalRate()).isCloseTo(2.0 / 3, within(1e-9));
        assertThat(totals.getBetabotResolutionRate()).isEqualTo(0.5);
        assertThat(totals.getInquiryAnswerRate()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("평가 전용 건은 세지 않는다")
    void excludesEvaluationHandover() {
        long evaluation = handover(1, true);
        message(evaluation, document(evaluation, 1), "answered", 100);
        handover(null, false);

        var totals = metricsRepository.findHandoverTotals();

        assertThat(totals.getApprovalRate()).isZero();
        assertThat(totals.getBetabotResolutionRate()).isNull();
        assertThat(totals.getBetabotP90Ms()).isNull();
    }

    @Test
    @DisplayName("정확도는 가장 최근에 끝난 시험용 평가의 graph 채점만으로 낸다")
    void usesLatestFinishedTestRun() {
        handover(null, true);
        result(run("test", "graph", "completed", "2026-12-20T00:00:00Z"), "graph", "q1", "graded", 1);
        long latest = run("test", "compare", "record_failed", "2026-12-21T00:00:00Z");
        result(latest, "graph", "q1", "graded", 5);
        result(latest, "graph", "q2", "graded", 4);
        result(latest, "graph", "q3", "error", null);
        result(latest, "vector", "q1", "graded", 1);
        result(run("dev", "graph", "completed", "2026-12-22T00:00:00Z"), "graph", "q1", "graded", 2);
        result(run("test", "graph", "failed", "2026-12-23T00:00:00Z"), "graph", "q1", "graded", 2);
        result(run("test", "graph", "running", null), "graph", "q1", "graded", 2);

        assertThat(metricsRepository.findLatestTestAccuracy()).isCloseTo(0.9, within(1e-9));
    }

    @Test
    @DisplayName("가장 최근 평가에 채점한 문항이 없으면 이전 평가로 대신하지 않고 null이다")
    void returnsNullWhenLatestRunHasNoGrade() {
        handover(null, true);
        result(run("test", "graph", "completed", "2026-12-20T00:00:00Z"), "graph", "q1", "graded", 5);
        result(run("test", "graph", "completed", "2026-12-21T00:00:00Z"), "graph", "q1", "error", null);

        assertThat(metricsRepository.findLatestTestAccuracy()).isNull();
    }
}
