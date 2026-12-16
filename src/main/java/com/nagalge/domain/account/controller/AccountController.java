package com.nagalge.domain.account.controller;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.InvitationService;
import com.nagalge.domain.account.service.Sessions;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "회사·권한")
public class AccountController {
    private final Sessions sessions;
    private final InvitationService service;

    public AccountController(Sessions sessions, InvitationService service) {
        this.sessions = sessions;
        this.service = service;
    }

    private ResponseCookie.ResponseCookieBuilder cookie(String value) {
        return ResponseCookie.from("nagalge_session", value)
                .secure(true)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/");
    }

    private ResponseEntity<Me> signed(Member m, int status) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.SET_COOKIE, cookie(sessions.open(m)).build().toString())
                .cacheControl(CacheControl.noStore())
                .body(service.me(m));
    }

    @PostMapping("/auth/login")
    @Operation(operationId = "login", summary = "로그인")
    public ResponseEntity<Me> login(@RequestBody @Valid Login body) {
        return signed(sessions.login(body.email(), body.password()), 200);
    }

    @PostMapping("/auth/logout")
    @Operation(operationId = "logout", summary = "현재 세션 종료")
    public ResponseEntity<Void> logout(
            @CookieValue(value = "nagalge_session", required = false) String token) {
        sessions.logout(token);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookie("").maxAge(0).build().toString())
                .build();
    }

    @GetMapping("/me")
    @Operation(operationId = "getMe", summary = "내 역할과 첫 화면 조회")
    public Me me(@CookieValue(value = "nagalge_session", required = false) String token) {
        return service.me(sessions.current(token));
    }

    @GetMapping("/invitations/{token}")
    @Operation(operationId = "getInvitationByToken", summary = "초대 확인")
    public ResponseEntity<Preview> preview(@PathVariable("token") String link) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(service.preview(link));
    }

    @PostMapping("/invitations/{token}/signup")
    @Operation(operationId = "signUpWithInvitation", summary = "초대 가입")
    public ResponseEntity<Me> signup(
            @PathVariable("token") String link, @RequestBody @Valid Signup body) {
        return signed(service.accept(link, body, null), 201);
    }

    @PostMapping("/invitations/{token}/accept")
    @Operation(operationId = "acceptInvitation", summary = "기존 계정 초대 수락")
    public Me accept(
            @PathVariable("token") String link,
            @CookieValue(value = "nagalge_session", required = false) String token) {
        return service.me(service.accept(link, null, token));
    }

    @GetMapping("/invitations")
    @Operation(operationId = "listSentInvitations", summary = "보낸 초대 조회")
    public Map<String, List<Invite>> list(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestParam(required = false) @Positive Long handoverId) {
        return Map.of(
                "items",
                service.list(
                        sessions.current(token),
                        handoverId == null ? null : handoverId.toString()));
    }

    @PostMapping("/invitations/{invitationId}/cancel")
    @Operation(operationId = "cancelInvitation", summary = "초대 취소")
    public Map<String, Object> cancel(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String invitationId) {
        return service.change(token, invitationId, null);
    }

    @PostMapping("/invitations/{invitationId}/resend")
    @Operation(operationId = "resendInvitation", summary = "초대 재발송")
    public Map<String, Object> resend(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @PathVariable String invitationId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return service.change(token, invitationId, key);
    }

    @PostMapping("/admin/companies")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createCompany", summary = "회사 등록과 관리자 초대")
    public Registration register(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Register body) {
        return service.register(token, key, body);
    }

    @PostMapping("/company/supervisors")
    @Operation(operationId = "inviteOrAssignSupervisor", summary = "상급자 초대 또는 자기 지정")
    public ResponseEntity<?> supervisor(
            @CookieValue(value = "nagalge_session", required = false) String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Supervisor body) {
        return service.supervisor(token, key, body);
    }
}
