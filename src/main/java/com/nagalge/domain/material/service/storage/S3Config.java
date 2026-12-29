package com.nagalge.domain.material.service.storage;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;

/** S3 연결. 키를 설정에 두지 않고 Fargate의 역할(IAM Role)과 AWS_REGION을 SDK가 찾아 쓴다 */
@Configuration
@ConditionalOnProperty(name = "nagalge.storage.type", havingValue = "s3")
public class S3Config {
    // 자료 처리 작업을 맡는 시간(3분)보다 짧아야 받는 동안 다른 서버가 이어받지 않는다
    private static final Duration TIMEOUT = Duration.ofMinutes(2);

    @Bean
    public S3Client s3Client() {
        return S3Client.builder()
                .overrideConfiguration(config -> config.apiCallTimeout(TIMEOUT))
                .build();
    }
}
