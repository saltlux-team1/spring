package com.nagalge.global.security;

import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.ErrorResponse;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.security.authentication.*;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.*;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.context.*;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;

@Configuration
public class SecurityConfig {
    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService users, BCryptPasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        provider.setForcePrincipalAsString(true);
        return new ProviderManager(provider);
    }

    @Bean
    DefaultCookieSerializer cookieSerializer() {
        var cookie = new DefaultCookieSerializer();
        cookie.setCookieName("nagalge_session");
        cookie.setCookiePath("/");
        cookie.setUseHttpOnlyCookie(true);
        cookie.setUseSecureCookie(true);
        cookie.setSameSite("Lax");
        return cookie;
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    private void error(HttpServletResponse response, ObjectMapper json, ErrorCode code) throws IOException {
        response.setStatus(code.getStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ErrorResponse.of(code));
    }

    @Bean
    AuthenticationEntryPoint authenticationEntryPoint(ObjectMapper json) {
        return (request, response, ex) -> error(response, json, ErrorCode.UNAUTHENTICATED);
    }

    @Bean
    AccessDeniedHandler accessDeniedHandler(ObjectMapper json) {
        return (request, response, ex) -> error(response, json, ErrorCode.FORBIDDEN);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityContextRepository contexts,
            AuthenticationEntryPoint entryPoint, AccessDeniedHandler denied, Environment environment) throws Exception {
        if (environment.matchesProfiles("dev", "local")) {
            http.addFilterBefore(new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                        FilterChain chain) throws ServletException, IOException {
                    var session = request.getSession(false);
                    if (session != null && System.currentTimeMillis() - session.getCreationTime()
                            >= Duration.ofHours(24).toMillis()) session.invalidate();
                    chain.doFilter(request, response);
                }
            }, SecurityContextHolderFilter.class);
        }
        return http.cors(Customizer.withDefaults())
                // 브라우저의 외부 출처는 CORS 허용 목록으로 제한하고 출처 없는 교차 요청도 차단한다.
                .csrf(csrf -> csrf.requireCsrfProtectionMatcher(request ->
                        "cross-site".equals(request.getHeader("Sec-Fetch-Site"))
                                && request.getHeader("Origin") == null
                                && !"GET".equals(request.getMethod())))
                .securityContext(context -> context.securityContextRepository(contexts))
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.disable())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint).accessDeniedHandler(denied))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**", "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/logout",
                                "/api/v1/invitations/*/signup").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/invitations/*").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasAuthority("super_admin")
                        .anyRequest().authenticated())
                .build();
    }
}
