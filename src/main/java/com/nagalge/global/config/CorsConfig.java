package com.nagalge.global.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 다른 주소에서 온 화면(React)의 요청을 허용하는 설정.
 * 개발할 때 React(5173)와 Spring(8080)은 포트가 달라서, 이 설정이 없으면 브라우저가 응답을 막는다.
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private final String[] allowedOrigins;

    public CorsConfig(@Value("${cors.allowed-origins}") String[] allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE")
                .allowedHeaders("*")
                // 로그인이 세션 쿠키 방식이라 쿠키를 주고받을 수 있게 한다
                .allowCredentials(true);
    }
}
