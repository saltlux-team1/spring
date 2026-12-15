package com.nagalge.global.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import org.springframework.context.annotation.Configuration;

/**
 * Swagger(API 문서 화면) 설정. 컨트롤러를 만들면 문서는 자동으로 생긴다.
 * 화면 주소: http://localhost:8080/swagger-ui.html
 */
@Configuration
@OpenAPIDefinition(info = @Info(title = "나, 갈게 API", version = "v1"))
public class OpenApiConfig {
}
