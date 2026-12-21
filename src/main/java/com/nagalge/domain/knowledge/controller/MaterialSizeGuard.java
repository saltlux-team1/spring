package com.nagalge.domain.knowledge.controller;

import com.nagalge.domain.knowledge.service.MaterialService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Map;
import java.util.UUID;

/**
 * 자료 올리기 본문을 받기 전에 요청 크기(Content-Length)를 보고, 건의 남은 용량을 넘으면 바로 거절한다.
 * multipart 는 지연 해석(resolve-lazily)이라 여기서 거절하면 파일을 디스크에 받지 않는다.
 */
@Component
@RequiredArgsConstructor
public class MaterialSizeGuard implements HandlerInterceptor, WebMvcConfigurer {
    // 웹 계층만 띄우는 테스트(@WebMvcTest)에는 서비스가 없어서 필요할 때 꺼낸다
    private final ObjectProvider<MaterialService> materialService;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/handovers/*/materials");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!"POST".equals(request.getMethod())) return true;
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken
                || !(auth.getPrincipal() instanceof String token)) return true;
        @SuppressWarnings("unchecked")
        var vars = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String handoverId = vars == null ? null : vars.get("handoverId");
        UUID key;
        try {
            key = UUID.fromString(request.getHeader("Idempotency-Key"));
        } catch (RuntimeException e) {
            return true; // 키가 없거나 틀리면 컨트롤러에서 422로 답한다
        }
        MaterialService service = materialService.getIfAvailable();
        if (handoverId != null && service != null) service.checkSize(token, handoverId, key, request.getContentLengthLong());
        return true;
    }
}
