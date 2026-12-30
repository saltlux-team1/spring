package com.nagalge.domain.material.service.storage;

import com.nagalge.domain.material.exception.MaterialProcessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.InputStreamSource;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.FileSystemUtils;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** 자료 원본을 S3에 둔다. Fargate의 디스크는 다시 배포하면 사라져 처리 중인 원본을 둘 수 없다 */
@Slf4j
@Component
@ConditionalOnProperty(name = "nagalge.storage.type", havingValue = "s3")
public class S3MaterialStorage implements MaterialStorage {
    private static final String CONTENT_TYPE = "application/octet-stream";

    private final S3Client s3Client;
    private final String bucket;

    public S3MaterialStorage(S3Client s3Client, @Value("${nagalge.storage.bucket}") String bucket) {
        Assert.hasText(bucket, "NAGALGE_STORAGE_BUCKET이 비어 있어요");
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

    @Override
    public String save(String companyId, String handoverId, InputStreamSource content, long size) {
        String path = toPrefix(companyId, handoverId) + UUID.randomUUID();
        // 전송을 다시 시도할 때 처음부터 읽을 수 있게 스트림이 아니라 여는 방법을 넘긴다
        s3Client.putObject(request -> request.bucket(bucket).key(path),
                RequestBody.fromContentProvider(() -> open(content), size, CONTENT_TYPE));

        return path;
    }

    @Override
    public <T> T read(String path, Function<Path, T> reader) {
        Path folder = createTempFolder();
        try {
            Path file = folder.resolve("original");
            download(path, file);

            return reader.apply(file);
        } finally {
            deleteTempFolder(folder);
        }
    }

    @Override
    public boolean delete(String path) {
        try {
            s3Client.deleteObject(request -> request.bucket(bucket).key(path));
            return true;
        } catch (SdkException e) {
            log.warn("S3에서 원본을 지우지 못했어요: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void deleteCase(String companyId, String handoverId) {
        String prefix = toPrefix(companyId, handoverId);
        // 목록 한 쪽은 최대 1,000개로, 한 번에 지울 수 있는 개수와 같다
        s3Client.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix))
                .forEach(this::deletePage);
    }

    private void deletePage(ListObjectsV2Response page) {
        if (page.contents().isEmpty()) return;

        List<ObjectIdentifier> objects = page.contents().stream()
                .map(object -> ObjectIdentifier.builder().key(object.key()).build())
                .toList();
        DeleteObjectsResponse response = s3Client.deleteObjects(request -> request
                .bucket(bucket)
                .delete(delete -> delete.objects(objects).quiet(true)));
        // 일부를 지우지 못해도 S3는 성공으로 답한다
        if (!response.errors().isEmpty()) {
            throw new IllegalStateException("S3 원본 " + response.errors().size() + "개를 지우지 못했어요");
        }
    }

    private void download(String path, Path file) {
        try {
            s3Client.getObject(request -> request.bucket(bucket).key(path), file);
        } catch (SdkException e) {
            log.warn("S3에서 원본을 받지 못했어요: {}", e.getClass().getSimpleName());
            throw MaterialProcessException.storageUnavailable();
        }
    }

    // 끝의 /가 없으면 건 1을 지울 때 건 10의 파일까지 지운다
    private static String toPrefix(String companyId, String handoverId) {
        return "uploads/" + companyId + "/" + handoverId + "/";
    }

    private static InputStream open(InputStreamSource content) {
        try {
            return content.getInputStream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path createTempFolder() {
        try {
            return Files.createTempDirectory("nagalge-original");
        } catch (IOException e) {
            throw MaterialProcessException.storageUnavailable();
        }
    }

    private static void deleteTempFolder(Path folder) {
        try {
            FileSystemUtils.deleteRecursively(folder);
        } catch (IOException e) {
            log.warn("원본 임시 폴더를 지우지 못했어요: {}", folder);
        }
    }
}
