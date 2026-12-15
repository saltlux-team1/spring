package com.nagalge.global.log;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 요청이 들어올 때마다 추적 번호(traceId)를 하나 만든다.
 * MDC 에 넣어 두면 그 요청을 처리하는 동안 찍는 모든 로그에 같은 번호가 붙는다.
 * 에러 응답에도 같은 번호를 넣으므로, 화면에 보인 번호로 로그를 찾을 수 있다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String TRACE_ID = "traceId";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        MDC.put(TRACE_ID, UUID.randomUUID().toString().replace("-", ""));
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 스레드는 다음 요청에 다시 쓰이므로 꼭 지운다
            MDC.remove(TRACE_ID);
        }
    }
}
