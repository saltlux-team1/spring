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

/** 로그인·로그아웃 (API-001, 002, 061), 초대와 가입 (API-003~008), 회사 등록과 상급자 지정 (API-009, 010) */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "회사·권한")
public class AccountController {
    private final Sessions sessions;
    private final InvitationService invitationService;

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final boolean dev;

    public AccountController(
            Sessions sessions,
            InvitationService invitationService,
            AuthenticationManager authenticationManager,
            SecurityContextRepository securityContextRepository,
            Environment environment) {
        this.sessions = sessions;
        this.invitationService = invitationService;
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
        dev = environment.matchesProfiles("dev", "local");
    }

    // 비밀번호를 확인하고 새 세션을 만든다. 로그인과 초대 가입이 같이 쓴다
    private ResponseEntity<Me> signIn(String email, String password, int status,
            HttpServletRequest request, HttpServletResponse response) {
        try {
            var authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(email, password));
            Me me = invitationService.getMe(sessions.current(authentication.getName()));
            var previous = request.getSession(false);
            if (previous != null) previous.invalidate();
            request.getSession().setMaxInactiveInterval(dev ? 86400 : 3600);
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authentication);
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(me);
        } catch (AuthenticationException ex) {
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
    }

    /** API-001 로그인 */
    @PostMapping("/auth/login")
    @Operation(operationId = "login", summary = "로그인")
    public ResponseEntity<Me> login(@RequestBody @Valid Login body,
            HttpServletRequest request, HttpServletResponse response) {
        return signIn(body.email(), body.password(), 200, request, response);
    }

    /** API-061 로그아웃 */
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
        Member member = invitationService.accept(link, body, null);
        return signIn(member.email, body.password(), 201, request, response);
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
    public Map<String, List<Invite>> list(
            @AuthenticationPrincipal String memberId,
            @RequestParam(required = false) @Positive Long handoverId) {
        return Map.of(
                "items",
                invitationService.list(
                        sessions.current(memberId),
                        handoverId == null ? null : handoverId.toString()));
    }

    /** API-007 초대 취소 */
    @PostMapping("/invitations/{invitationId}/cancel")
    @Operation(operationId = "cancelInvitation", summary = "초대 취소")
    public Map<String, Object> cancel(
            @AuthenticationPrincipal String memberId,
            @PathVariable String invitationId) {
        return invitationService.cancel(memberId, invitationId);
    }

    /** API-008 같은 사람에게 다시 보내기 */
    @PostMapping("/invitations/{invitationId}/resend")
    @Operation(operationId = "resendInvitation", summary = "초대 재발송")
    public Map<String, Object> resend(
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
    public ResponseEntity<?> assignSupervisor(
            @AuthenticationPrincipal String memberId,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody @Valid Supervisor body) {
        var result = invitationService.assignSupervisor(memberId, key, body);
        return ResponseEntity.status(result.containsKey("invitation") ? 201 : 200).body(result);
    }
}
