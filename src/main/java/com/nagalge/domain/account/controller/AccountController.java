package com.nagalge.domain.account.controller;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.service.InvitationService;
import com.nagalge.domain.account.service.LoginService;
import com.nagalge.domain.account.service.Sessions;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

/** 로그인·로그아웃 (API-001, 002, 061), 초대와 가입 (API-003~008), 회사 등록과 상급자 지정 (API-009, 010) */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "회사·권한")
public class AccountController {
    private final Sessions sessions;
    private final InvitationService invitationService;
    private final LoginService loginService;

    public AccountController(Sessions sessions, InvitationService invitationService, LoginService loginService) {
        this.sessions = sessions;
        this.invitationService = invitationService;
        this.loginService = loginService;
    }

    /** API-001 로그인 */
    @PostMapping("/auth/login")
    @Operation(operationId = "login", summary = "로그인")
    public ResponseEntity<Me> login(@RequestBody @Valid Login body,
            HttpServletRequest request, HttpServletResponse response) {
        Me me = loginService.login(body.email(), body.password(), request, response);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(me);
    }

    /** API-061 로그아웃 */
    @PostMapping("/auth/logout")
    @Operation(operationId = "logout", summary = "현재 세션 종료")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        loginService.logout(request, response);
        return ResponseEntity.noContent().build();
    }

    /** API-002 내 계정과 첫 화면 */
    @GetMapping("/me")
    @Operation(operationId = "getMe", summary = "내 역할과 첫 화면 조회")
    public Me getMe(@AuthenticationPrincipal String memberId) {
        return invitationService.getMe(sessions.current(memberId));
    }

    /** API-003 초대 링크 열기 */
    @GetMapping("/invitations/{token}")
    @Operation(operationId = "getInvitationByToken", summary = "초대 확인")
    public ResponseEntity<Preview> getInvitation(@PathVariable("token") String link) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(invitationService.getInvitation(link));
    }

    /** API-004 초대로 가입 */
    @PostMapping("/invitations/{token}/signup")
    @Operation(operationId = "signUpWithInvitation", summary = "초대 가입")
    public ResponseEntity<Me> signup(
            @PathVariable("token") String link, @RequestBody @Valid Signup body,
            HttpServletRequest request, HttpServletResponse response) {
        Me me = loginService.signup(link, body, request, response);
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(me);
    }

    /** API-005 회원이 초대 수락 */
    @PostMapping("/invitations/{token}/accept")
    @Operation(operationId = "acceptInvitation", summary = "기존 계정 초대 수락")
    public Me accept(
            @PathVariable("token") String link,
            @AuthenticationPrincipal String memberId) {
        return invitationService.getMe(invitationService.accept(link, null, memberId));
    }

    /** API-006 내가 보낸 초대 목록 */
    @GetMapping("/invitations")
    @Operation(operationId = "listSentInvitations", summary = "보낸 초대 조회")
    public Invites list(
            @AuthenticationPrincipal String memberId,
            @RequestParam(required = false) @Positive Long handoverId) {
        return new Invites(invitationService.list(
                sessions.current(memberId),
                handoverId == null ? null : handoverId.toString()));
    }

    /** API-007 초대 취소 */
    @PostMapping("/invitations/{invitationId}/cancel")
    @Operation(operationId = "cancelInvitation", summary = "초대 취소")
    public ChangedInvite cancel(
            @AuthenticationPrincipal String memberId,
            @PathVariable String invitationId) {
        return invitationService.cancel(memberId, invitationId);
    }

    /** API-008 같은 사람에게 다시 보내기 */
    @PostMapping("/invitations/{invitationId}/resend")
    @Operation(operationId = "resendInvitation", summary = "초대 재발송")
    public ChangedInvite resend(
            @AuthenticationPrincipal String memberId,
            @PathVariable String invitationId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return invitationService.resend(memberId, invitationId, key);
    }

    /** API-009 회사 등록과 관리자 초대 */
    @PostMapping("/admin/companies")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createCompany", summary = "회사 등록과 관리자 초대")
    public Registration register(
            @AuthenticationPrincipal String memberId,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Register body) {
        return invitationService.register(memberId, key, body);
    }

    /** API-010 상급자 초대·지정 */
    @PostMapping("/company/supervisors")
    @Operation(operationId = "inviteOrAssignSupervisor", summary = "상급자 초대 또는 자기 지정")
    public ResponseEntity<AssignedSupervisor> assignSupervisor(
            @AuthenticationPrincipal String memberId,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Supervisor body) {
        var result = invitationService.assignSupervisor(memberId, key, body);
        return ResponseEntity.status(result.invitation() != null ? 201 : 200).body(result);
    }
}
