package com.nagalge.domain.material.service.storage;

import com.nagalge.domain.material.exception.MaterialProcessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.InputStreamSource;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import java.io.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.function.Function;

/** 자료 원본을 서버의 폴더에 둔다. AWS 없이 개발하고 테스트할 때 쓴다 */
@Component
@ConditionalOnProperty(name = "nagalge.storage.type", havingValue = "local", matchIfMissing = true)
public class LocalMaterialStorage implements MaterialStorage {
    private final Path root;

    public LocalMaterialStorage(@Value("${nagalge.storage.dir}") String dir) {
        this.root = Path.of(dir).toAbsolutePath().normalize();
    }

    @Override
    public String save(String companyId, String handoverId, InputStreamSource content, long size) {
        String path = companyId + "/" + handoverId + "/" + UUID.randomUUID();
        Path target = resolve(path);
        boolean created = false;
        try (var input = content.getInputStream()) {
            Files.createDirectories(target.getParent());
            try (var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                input.transferTo(output);
            }
        } catch (IOException e) {
            if (created) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
            }
            throw new UncheckedIOException(e);
        }
        return path;
    }

    @Override
    public <T> T read(String path, Function<Path, T> reader) {
        Path file = resolve(path);
        if (!Files.isReadable(file)) throw MaterialProcessException.storageUnavailable();

        return reader.apply(file);
    }

    @Override
    public boolean delete(String path) {
        Path target = resolve(path);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ignored) {
            // 아래에서 남았는지 확인한다
        }
        return Files.notExists(target);
    }

    @Override
    public void deleteCase(String companyId, String handoverId) {
        try {
            FileSystemUtils.deleteRecursively(resolve(companyId + "/" + handoverId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path resolve(String path) {
        Path target = root.resolve(path).normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("storage path");

        return target;
    }
}
