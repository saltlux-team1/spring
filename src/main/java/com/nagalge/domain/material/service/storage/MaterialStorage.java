package com.nagalge.domain.material.service.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import java.io.*;
import java.nio.file.*;
import java.util.UUID;

/** 자료 원본을 서버의 폴더에 두고, 읽고, 지운다 */
@Component
public class MaterialStorage {
    private final Path root;

    public MaterialStorage(@Value("${nagalge.storage.dir}") String dir) {
        this.root = Path.of(dir).toAbsolutePath().normalize();
    }

    // 저장한 위치(storage_path)를 돌려준다
    public String save(String companyId, String handoverId, InputStream content) {
        String path = companyId + "/" + handoverId + "/" + UUID.randomUUID();
        Path target = resolve(path);
        boolean created = false;
        try (content) {
            Files.createDirectories(target.getParent());
            try (var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                content.transferTo(output);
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

    // 원본을 읽을 수 있는 파일 위치
    public Path file(String path) {
        return resolve(path);
    }

    public void delete(String path) {
        // 남은 파일은 건을 닫을 때 폴더째 지운다
        remove(path);
    }

    // 지우고, 파일이 정말 없는지 돌려준다
    public boolean remove(String path) {
        Path target = resolve(path);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ignored) {
            // 아래에서 남았는지 확인한다
        }
        return Files.notExists(target);
    }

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
