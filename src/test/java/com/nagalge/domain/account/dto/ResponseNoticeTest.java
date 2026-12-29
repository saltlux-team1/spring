package com.nagalge.domain.account.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.nagalge.domain.account.dto.AccountDto.AssignedSupervisor;
import com.nagalge.domain.account.dto.AccountDto.ChangedInvite;
import com.nagalge.domain.handover.dto.HandoverDto.ChangedHandover;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** 화면은 notice가 있는지로 이미 처리된 요청을 구분한다. 없을 때 null로 나가면 안 된다 (API-007, 008, 010, 017, 018) */
class ResponseNoticeTest {
    private final JsonMapper jsonMapper = new JsonMapper();

    @Test
    @DisplayName("처음 처리한 요청이면 notice가 응답에서 빠진다")
    void leavesOutNoticeWhenNewlyDone() {
        assertEquals("{\"invitation\":null}", jsonMapper.writeValueAsString(new ChangedInvite(null, null)));
        assertEquals("{\"handover\":null}", jsonMapper.writeValueAsString(new ChangedHandover(null, null)));
        assertEquals("{\"memberId\":\"1\",\"role\":\"supervisor\"}",
                jsonMapper.writeValueAsString(new AssignedSupervisor(null, "1", "supervisor", null)));
    }

    @Test
    @DisplayName("이미 처리한 요청이면 notice가 나간다")
    void includesNoticeWhenAlreadyDone() {
        assertEquals("{\"handover\":null,\"notice\":\"already_done\"}",
                jsonMapper.writeValueAsString(new ChangedHandover(null, "already_done")));
    }
}
