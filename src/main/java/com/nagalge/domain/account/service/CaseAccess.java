package com.nagalge.domain.account.service;

import com.nagalge.domain.account.dto.AccountDto.CaseRole;
import com.nagalge.domain.account.entity.Member;

import java.util.List;

/** 계정 쪽에서 인수인계 건의 역할과 참여를 물어보는 창구. 구현은 HandoverService다 */
public interface CaseAccess {
    List<CaseRole> roles(Member member);

    boolean canJoin(String id, String role, Member.Company company);

    void join(String id, String role, Member member, String invitationId);

    default boolean canSee(Member member, String id) {
        return roles(member).stream().anyMatch(caseRole -> caseRole.handoverId().equals(id));
    }
}
