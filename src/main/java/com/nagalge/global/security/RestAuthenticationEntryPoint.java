package com.nagalge.global.security;

import com.nagalge.global.exception.ErrorCode;
import com.nagalge.global.response.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 인증 실패(401) 응답을 쓰는 곳. 화면용 체인과 내부 API 체인이 함께 쓴다.
 * 필터가 실패 이유를 요청 속성(ERROR_CODE_ATTRIBUTE)에 남겼으면 그 코드로, 없으면 UNAUTHENTICATED 로 응답한다.
 */
@Component
public class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {
    public static final String ERROR_CODE_ATTRIBUTE = RestAuthenticationEntryPoint.class.getName() + ".errorCode";

    private final ObjectMapper objectMapper;

    public RestAuthenticationEntryPoint(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void commence(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException authException
    ) throws IOException {
        ErrorCode errorCode = request.getAttribute(ERROR_CODE_ATTRIBUTE) instanceof ErrorCode code
                ? code
                : ErrorCode.UNAUTHENTICATED;

        response.setStatus(errorCode.getStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getOutputStream(), ErrorResponse.of(errorCode));
    }
}
