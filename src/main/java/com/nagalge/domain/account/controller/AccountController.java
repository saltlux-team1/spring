package com.nagalge.domain.account.controller;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.InvitationService;
import com.nagalge.domain.account.service.Sessions;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import com.nagalge.global.exception.*;
import jakarta.servlet.http.*;
import org.springframework.security.authentication.*;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.core.env.Environment;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "회사·권한")
public class AccountController {
    private final Sessions sessions;
    private final InvitationService service;

    private final AuthenticationManager manager;
    private final SecurityContextRepository contexts;
    private final boolean dev;

    public AccountController(Sessions sessions, InvitationService service, AuthenticationManager manager,
            SecurityContextRepository contexts, Environment environment) {
        this.sessions = sessions;
        this.service = service;
        this.manager = manager;
        this.contexts = contexts;
        dev = environment.matchesProfiles("dev", "local");
    }

    private ResponseEntity<Me> signed(String email, String password, int status,
            HttpServletRequest request, HttpServletResponse response) {
        try {
            var auth = manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(email, password));
            Me me = service.me(sessions.current(auth.getName()));
            var previous = request.getSession(false);
            if (previous != null) previous.invalidate();
            request.getSession().setMaxInactiveInterval(dev ? 86400 : 3600);
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            contexts.saveContext(context, request, response);
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(me);
        } catch (AuthenticationException ex) {
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
    }

    @PostMapping("/auth/login")
    @Operation(operationId = "login", summary = "로그인")
    public ResponseEntity<Me> login(@RequestBody @Valid Login body,
            HttpServletRequest request, HttpServletResponse response) {
        return signed(body.email(), body.password(), 200, request, response);
    }

    @PostMapping("/auth/logout")
    @Operation(operationId = "logout", summary = "현재 세션 종료")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        var session = request.getSession(false);
        if (session != null) {
            session.invalidate();
            return ResponseEntity.noContent().build();
        }
        var expired = ResponseCookie.from("nagalge_session", "").secure(true).httpOnly(true)
                .sameSite("Lax").path("/").maxAge(0).build();
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, expired.toString()).build();
    }

    @GetMapping("/me")
    @Operation(operationId = "getMe", summary = "내 역할과 첫 화면 조회")
    public Me me(@AuthenticationPrincipal String token) {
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
            @PathVariable("token") String link, @RequestBody @Valid Signup body,
            HttpServletRequest request, HttpServletResponse response) {
        Member member = service.accept(link, body, null);
        return signed(member.email, body.password(), 201, request, response);
    }

    @PostMapping("/invitations/{token}/accept")
    @Operation(operationId = "acceptInvitation", summary = "기존 계정 초대 수락")
    public Me accept(
            @PathVariable("token") String link,
            @AuthenticationPrincipal String token) {
        return service.me(service.accept(link, null, token));
    }

    @GetMapping("/invitations")
    @Operation(operationId = "listSentInvitations", summary = "보낸 초대 조회")
    public Map<String, List<Invite>> list(
            @AuthenticationPrincipal String token,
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
            @AuthenticationPrincipal String token,
            @PathVariable String invitationId) {
        return service.change(token, invitationId, null);
    }

    @PostMapping("/invitations/{invitationId}/resend")
    @Operation(operationId = "resendInvitation", summary = "초대 재발송")
    public Map<String, Object> resend(
            @AuthenticationPrincipal String token,
            @PathVariable String invitationId,
            @RequestHeader("Idempotency-Key") UUID key) {
        return service.change(token, invitationId, key);
    }

    @PostMapping("/admin/companies")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createCompany", summary = "회사 등록과 관리자 초대")
    public Registration register(
            @AuthenticationPrincipal String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Register body) {
        return service.register(token, key, body);
    }

    @PostMapping("/company/supervisors")
    @Operation(operationId = "inviteOrAssignSupervisor", summary = "상급자 초대 또는 자기 지정")
    public ResponseEntity<?> supervisor(
            @AuthenticationPrincipal String token,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Supervisor body) {
        var result = service.supervisor(token, key, body);
        return ResponseEntity.status(result.containsKey("invitation") ? 201 : 200).body(result);
    }
}
