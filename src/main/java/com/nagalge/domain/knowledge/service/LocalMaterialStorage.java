package com.nagalge.domain.knowledge.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import java.io.*;
import java.nio.file.*;
import java.util.UUID;

@Component
public class LocalMaterialStorage implements MaterialStorage {
    private final Path root;

    public LocalMaterialStorage(@Value("${nagalge.storage.dir}") String dir) {
        this.root = Path.of(dir).toAbsolutePath().normalize();
    }

    @Override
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

    @Override
    public Path file(String path) {
        return resolve(path);
    }

    @Override
    public void delete(String path) {
        // 남은 파일은 건을 닫을 때 폴더째 지운다
        remove(path);
    }

    @Override
    public boolean remove(String path) {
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
        Path p = root.resolve(path).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("storage path");
        return p;
    }
}
