package com.nagalge.global.security;

import com.nagalge.global.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/* AI 서버 -> Spring 내부 호출(/internal/**) 인증 필터 */
public class InternalServiceTokenFilter extends OncePerRequestFilter {
    // Bearer {aiServiceToken}, X-Run-Scope 헤더 확인
    public static final String RUN_SCOPE_HEADER = "X-Run-Scope";
    private static final String BEARER = "Bearer ";

    private final byte[] expectedToken;
    private final RunScopes runScopes;

    public InternalServiceTokenFilter(String expectedToken, RunScopes runScopes) {
        this.runScopes = runScopes;
        this.expectedToken = expectedToken == null ? new byte[0] : expectedToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {

        // Authorization 검사
        String header = request.getHeader("Authorization");
        if (expectedToken.length == 0 || header == null || !header.startsWith(BEARER)
                || !MessageDigest.isEqual(expectedToken,
                header.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8))) {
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
        var auth = new UsernamePasswordAuthenticationToken(
                runScope, null, AuthorityUtils.createAuthorityList("ai_service"));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);

        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // 인증 정보 없이 다음 필터로 넘긴다. 응답은 RestAuthenticationEntryPoint 가 쓴다.
    private void reject(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
                        ErrorCode code) throws ServletException, IOException {
        request.setAttribute(RestAuthenticationEntryPoint.ERROR_CODE_ATTRIBUTE, code);
        chain.doFilter(request, response);
    }
}
