package com.nagalge.domain.account.service;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;

/**
 * 비밀번호를 확인해 세션을 만들고 없앤다 (API-001, 004, 061).
 * 트랜잭션은 걸지 않는다. 가입한 계정이 저장된 다음에 로그인해야 한다
 */
@Service
public class LoginService {
    private static final int SESSION_SECONDS = 60 * 60;
    private static final int DEV_SESSION_SECONDS = 24 * 60 * 60;    // 개발 환경은 하루 동안 로그인을 유지한다
    private static final String SESSION_COOKIE = "nagalge_session";    // SecurityConfig의 쿠키 이름과 같아야 한다

    private final Sessions sessions;
    private final InvitationService invitationService;
    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final boolean dev;

    public LoginService(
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

    /** API-001 로그인 */
    public Me login(String email, String password, HttpServletRequest request, HttpServletResponse response) {
        try {
            var authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(email, password));
            Me me = invitationService.getMe(sessions.current(authentication.getName()));

            // 로그인 전에 쓰던 세션은 버리고 새로 만든다
            var previous = request.getSession(false);
            if (previous != null) previous.invalidate();
            request.getSession().setMaxInactiveInterval(dev ? DEV_SESSION_SECONDS : SESSION_SECONDS);

            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authentication);
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            return me;
        } catch (AuthenticationException ex) {
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
    }

    /** API-004 초대로 가입하고 바로 로그인 */
    public Me signup(String link, Signup signup, HttpServletRequest request, HttpServletResponse response) {
        Member member = invitationService.accept(link, signup, null);
        return login(member.email, signup.password(), request, response);
    }

    /** API-061 로그아웃 */
    public void logout(HttpServletRequest request, HttpServletResponse response) {
        SecurityContextHolder.clearContext();
        var session = request.getSession(false);
        if (session != null) {
            session.invalidate();
            return;
        }

        // 세션이 이미 없으면 브라우저에 남은 쿠키만 지운다
        var expired = ResponseCookie.from(SESSION_COOKIE, "").secure(true).httpOnly(true)
                .sameSite("Lax").path("/").maxAge(0).build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
    }
}
