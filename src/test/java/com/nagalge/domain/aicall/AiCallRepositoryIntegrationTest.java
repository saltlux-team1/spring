package com.nagalge.domain.aicall;

import static org.junit.jupiter.api.Assertions.*;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.dto.AiCallDto.ToolCall;
import com.nagalge.domain.aicall.repository.AiCallRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** AI 호출 기록 공용 저장. 베타봇 답과 함께 저장하는 흐름은 BetabotIntegrationTest 에서 확인한다 */
@SpringBootTest
@Transactional
class AiCallRepositoryIntegrationTest {
    private static final OffsetDateTime CALLED_AT = OffsetDateTime.parse("2026-12-29T13:00:00+09:00");

    @Autowired AiCallRepository aiCallRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    private long companyId;
    private long handoverId;

    @BeforeEach
    void setup() {
        companyId = jdbcTemplate.queryForObject(
                "insert into companies (name, request_key) values ('회사', gen_random_uuid()) returning id", Long.class);
        handoverId = jdbcTemplate.queryForObject("""
                insert into handovers (company_id, request_key, status, material_status)
                values (?, gen_random_uuid(), 'drafting', 'ready') returning id
                """, Long.class, companyId);
    }

    @Test
    @DisplayName("베타봇이 아닌 호출은 messageId 없이 저장한다")
    void saveWithoutMessage() {
        aiCallRepository.save(companyId, handoverId, null, List.of(aiCall("c1", "draft")), List.of());

        Map<String, Object> saved = jdbcTemplate.queryForMap("select * from ai_calls where handover_id = ?", handoverId);
        assertNull(saved.get("message_id"));
        assertEquals("draft", saved.get("purpose"));
        assertEquals(1300, saved.get("input_tokens"));
        assertEquals(0, new BigDecimal("0.006").compareTo((BigDecimal) saved.get("cost_usd")));
    }

    @Test
    @DisplayName("도구 호출은 자기를 부른 AI 호출에 순서대로 연결한다")
    void saveLinksToolCalls() {
        aiCallRepository.save(
                companyId,
                handoverId,
                null,
                List.of(aiCall("c1", "draft"), aiCall("c2", "draft")),
                List.of(toolCall("c1", "chunk:1"), toolCall("c2", "chunk:2"), toolCall("c1", "chunk:3"))
        );

        List<String> saved = jdbcTemplate.queryForList("""
                select c.call_ref || ' ' || t.call_index || ' ' || t.target_id
                  from ai_tool_calls t join ai_calls c on c.id = t.ai_call_id
                 where t.handover_id = ? order by c.call_ref, t.call_index
                """, String.class, handoverId);
        assertEquals(List.of("c1 0 chunk:1", "c1 1 chunk:3", "c2 0 chunk:2"), saved);
    }

    @Test
    @DisplayName("어느 AI 호출에서 나왔는지 모르는 도구 호출은 저장하지 않는다")
    void saveSkipsUnknownToolCall() {
        aiCallRepository.save(
                companyId,
                handoverId,
                null,
                List.of(aiCall("c1", "draft")),
                List.of(toolCall("c9", "chunk:1"))
        );

        assertEquals(1, count("ai_calls"));
        assertEquals(0, count("ai_tool_calls"));
    }

    @Test
    @DisplayName("AI 서버를 두 번 부르면 callRef 가 같아도 모두 저장한다")
    void saveSameCallRefTwice() {
        aiCallRepository.save(companyId, handoverId, null, List.of(aiCall("c1", "draft")), List.of());
        aiCallRepository.save(companyId, handoverId, null, List.of(aiCall("c1", "followup")), List.of());

        assertEquals(2, count("ai_calls"));
    }

    @Test
    @DisplayName("기록이 없으면 아무것도 저장하지 않는다")
    void saveNothing() {
        aiCallRepository.save(companyId, handoverId, null, List.of(), List.of());

        assertEquals(0, count("ai_calls"));
    }

    private int count(String table) {

        return jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where handover_id = ?", Integer.class, handoverId);
    }

    private static AiCall aiCall(String callRef, String purpose) {

        return new AiCall(
                callRef, purpose, "model", "draft-1", "none", CALLED_AT, 1300, 90, 0, 0,
                new BigDecimal("0.006"), null, 3200, "success", null, "trace"
        );
    }

    private static ToolCall toolCall(String callRef, String targetId) {

        return new ToolCall(
                callRef, "run-draft-1", "find_evidence", targetId, Map.of("limit", 20), "success", CALLED_AT
        );
    }
}
