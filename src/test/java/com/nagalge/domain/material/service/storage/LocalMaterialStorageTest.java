package com.nagalge.domain.material.service.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalMaterialStorageTest {
    @TempDir Path root;

    @Test
    @DisplayName("저장하다 실패하면 쓰다 만 파일을 지운다")
    void removesPartialFileWhenCopyFails() throws IOException {
        var storage = new LocalMaterialStorage(root.toString());
        var failure = new IOException("원본 읽기 실패");
        var content = new InputStream() {
            private boolean deliveredFirstByte;

            @Override
            public int read() throws IOException {
                if (deliveredFirstByte) throw failure;
                deliveredFirstByte = true;
                return 1;
            }
        };

        var error = assertThrows(UncheckedIOException.class, () -> storage.save("1", "2", () -> content, 2));

        assertSame(failure, error.getCause());
        try (var files = Files.list(root.resolve("1/2"))) {
            assertEquals(0, files.count());
        }
    }
}
