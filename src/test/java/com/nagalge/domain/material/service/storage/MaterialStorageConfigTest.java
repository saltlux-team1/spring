package com.nagalge.domain.material.service.storage;

import com.nagalge.global.config.S3Config;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class MaterialStorageConfigTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(S3Config.class, S3MaterialStorage.class, LocalMaterialStorage.class)
            .withPropertyValues("nagalge.storage.dir=build/test-storage", "nagalge.storage.bucket=test-bucket")
            .withSystemProperties("aws.region=ap-northeast-2");

    @Test
    @DisplayName("설정이 없으면 서버 폴더에 저장한다")
    void usesLocalFolderByDefault() {
        runner.run(context -> assertInstanceOf(LocalMaterialStorage.class, context.getBean(MaterialStorage.class)));
    }

    @Test
    @DisplayName("s3로 설정하면 S3에 저장한다")
    void usesS3WhenConfigured() {
        runner.withPropertyValues("nagalge.storage.type=s3")
                .run(context -> assertInstanceOf(S3MaterialStorage.class, context.getBean(MaterialStorage.class)));
    }
}
