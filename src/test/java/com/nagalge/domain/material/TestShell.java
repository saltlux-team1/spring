package com.nagalge.domain.material;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 테스트에서 진짜 kordoc 대신 실행할 셸. Windows에는 /bin/sh가 없어 Git에 들어 있는 sh.exe를 쓴다 */
public final class TestShell {
    private static final String ENV_NAME = "TEST_KORDOC_SHELL";
    private static final String UNIX_SHELL = "/bin/sh";
    private static final String GIT_SHELL = "Git\\bin\\sh.exe";

    private TestShell() {
    }

    /** Git을 다른 곳에 설치했으면 환경 변수 TEST_KORDOC_SHELL로 경로를 정한다 */
    public static String find() {
        String chosen = System.getenv(ENV_NAME);
        if (chosen != null && !chosen.isBlank()) return chosen;
        if (!System.getProperty("os.name").startsWith("Windows")) return UNIX_SHELL;

        return findGitShell();
    }

    private static String findGitShell() {
        // 모든 사용자용으로 설치한 곳과 내 계정에만 설치한 곳
        List<String> folders = List.of(
                System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files"),
                System.getenv().getOrDefault("LOCALAPPDATA", "") + "\\Programs");

        return folders.stream()
                .map(folder -> folder + "\\" + GIT_SHELL)
                .filter(path -> Files.isExecutable(Path.of(path)))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Git의 sh.exe를 찾지 못했어요. " + ENV_NAME + "에 경로를 적어 주세요."));
    }
}
