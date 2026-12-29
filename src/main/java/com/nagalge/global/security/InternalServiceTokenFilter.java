package com.nagalge.global.security;

import com.nagalge.global.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** AI 서버 -> Spring 내부 호출(/internal/) 인증 필터. 서비스 토큰과 X-Run-Scope 헤더를 확인한다 */
public class InternalServiceTokenFilter extends OncePerRequestFilter {
    public static final String RUN_SCOPE_HEADER = "X-Run-Scope";
    private static final String BEARER = "Bearer ";
    private static final String AI_SERVICE = "ai_service";     // SecurityConfig 가 확인하는 권한 이름

    private final byte[] expectedToken;
    private final RunScopes runScopes;

    public InternalServiceTokenFilter(String expectedToken, RunScopes runScopes) {
        this.runScopes = runScopes;
        this.expectedToken = expectedToken == null ? new byte[0] : expectedToken.getBytes(StandardCharsets.UTF_8);
    }

    /* 서비스 토큰을 먼저, 실행 범위를 다음에 확인한다. 통과하면 RunScope 를 Controller 에서 꺼내 쓸 수 있다 */
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain
    ) throws ServletException, IOException {

        if (!hasValidToken(request)) {
            // 실패 이유만 남기고 넘긴다 -> 인가 단계에서 막히고 EntryPoint 가 이 코드로 401 응답
            reject(request, response, chain, ErrorCode.SERVICE_UNAUTHORIZED);
            return;
        }

        // X-Run-Scope 의 서명과 만료 검사. 요청한 회사·건과 같은지는 본문을 읽은 뒤 서비스에서 본다
        RunScope runScope = runScopes.verify(request.getHeader(RUN_SCOPE_HEADER));
        if (runScope == null) {
            reject(request, response, chain, ErrorCode.RUN_SCOPE_INVALID);
            return;
        }

        // 토큰 검사 통과한 요청 -> AI 서버의 요청으로 인증 처리 -> Controller
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                runScope,
                null,
                AuthorityUtils.createAuthorityList(AI_SERVICE)
        );
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);

        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /* 토큰을 설정하지 않은 서버는 모든 요청을 막는다. 걸린 시간으로 토큰을 짐작하지 못하게 isEqual 로 비교한다 */
    private boolean hasValidToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (expectedToken.length == 0 || header == null || !header.startsWith(BEARER)) return false;

        byte[] token = header.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8);

        return MessageDigest.isEqual(expectedToken, token);
    }

    /* 인증 정보 없이 다음 필터로 넘긴다. 응답은 RestAuthenticationEntryPoint 가 쓴다 */
    private void reject(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain,
            ErrorCode errorCode
    ) throws ServletException, IOException {
        request.setAttribute(RestAuthenticationEntryPoint.ERROR_CODE_ATTRIBUTE, errorCode);
        chain.doFilter(request, response);
    }
}
