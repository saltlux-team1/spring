package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 등록한 작업을 스케줄러가 스스로 꺼내 가짜 AI 서버를 부르고 질문을 저장하는지 확인한다. */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // 스케줄러가 다른 테스트의 작업을 가져가지 않게 한다.
class FollowupFullFlowVerificationTest {
    private static final HttpServer AI = startAi();

    @Autowired JdbcTemplate jdbc;
    @Autowired FollowupJobRepository jobs;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("nagalge.ai.base-url", () -> "http://127.0.0.1:" + AI.getAddress().getPort());
        properties.add("nagalge.internal.backend-service-token", () -> "followup-flow-outbound");
        properties.add("nagalge.ai.followup-enabled", () -> "true");
        properties.add("nagalge.ai.followup-poll-interval", () -> "200ms");
    }

    @AfterAll
    static void stopAi() {
        AI.stop(0);
    }

    @Test
    void schedulerPicksUpJobCallsAiAndSavesQuestion() throws Exception {
        long company = insert("insert into companies (name, request_key) values ('Followup flow', ?) returning id",
                UUID.randomUUID());
        try {
            long handover = insert("""
                    insert into handovers (company_id, request_key, status, material_status)
                    values (?, ?, 'drafting', 'processed') returning id
                    """, company, UUID.randomUUID());
            long question = insert("""
                    insert into handover_questions
                        (company_id, handover_id, section_order, section_name, question_order, question_text, is_required)
                    values (?, ?, 1, '업무', 1, '정산 담당자', true) returning id
                    """, company, handover);
            jdbc.update("insert into work_items (company_id, handover_id, question_id) values (?, ?, ?)",
                    company, handover, question);

            assertTrue(jobs.enqueueForEmptyItems(company, handover, UUID.randomUUID()));

            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!"succeeded".equals(jobStatus(handover)) && System.nanoTime() < deadline) Thread.sleep(100);
            assertEquals("succeeded", jobStatus(handover));
            assertEquals("정산 담당자는 누구인가요?", jdbc.queryForObject("""
                    select question_text from followup_questions
                    where handover_id = ? and question_id = ? and status = 'waiting'
                    """, String.class, handover, question));
        } finally {
            jdbc.update("delete from handovers where company_id = ?", company);
            jdbc.update("delete from companies where id = ?", company);
        }
    }

    private long insert(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String jobStatus(long handover) {
        return jdbc.queryForObject("select status from jobs where handover_id = ?", String.class, handover);
    }

    /** 받은 첫 번째 빈 항목에 질문 하나를 돌려준다. */
    private static HttpServer startAi() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/v1/followups", exchange -> {
                try (exchange) {
                    String itemId = new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes())
                            .path("emptyItems").path(0).path("workItemId").asString();
                    byte[] body = """
                            {"conversationId":"verification","results":[
                              {"workItemId":"%s","action":"ask","question":"정산 담당자는 누구인가요?"}
                            ],"aiCalls":[],"toolCalls":[]}
                            """.formatted(itemId).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
