package com.nagalge.global.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

/** X-Run-Scope 토큰 발급과 검증 */
class RunScopesTest {
    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000);

    private final RunScopes runScopes = new RunScopes("test-secret");
    private final RunScope runScope = new RunScope(RunScope.FIND_EVIDENCE, "3", "5", "1", "run-1");

    @Test
    @DisplayName("만든 토큰은 60초 동안만 맞다")
    void verifyAcceptsTokenFor60Seconds() {
        String token = runScopes.issue(runScope, NOW);
        assertEquals(runScope, runScopes.verify(token, NOW));
        assertEquals(runScope, runScopes.verify(token, NOW.plusSeconds(59)));
        assertNull(runScopes.verify(token, NOW.plusSeconds(60)));
    }

    @Test
    @DisplayName("내용이나 서명을 바꾸면 거절한다")
    void verifyRejectsChangedToken() {
        String token = runScopes.issue(runScope, NOW);
        assertNull(runScopes.verify(token.replace("/3/5/", "/3/6/"), NOW));
        assertNull(runScopes.verify(token.substring(0, token.length() - 1), NOW));
        assertNull(new RunScopes("other-secret").verify(token, NOW));
    }

    @Test
    @DisplayName("형식이 다르면 거절한다")
    void verifyRejectsWrongFormat() {
        for (String token : new String[]{null, "", ".", "test", "beta-answer:3:5:run", "a/b.c"}) {
            assertNull(runScopes.verify(token, NOW));
        }
    }

    @Test
    @DisplayName("키가 없으면 서버마다 다른 임시 키를 쓴다")
    void blankSecretUsesTemporaryKey() {
        RunScopes one = new RunScopes("");
        assertNotNull(one.verify(one.forEvidence("3", "5", "1", "run-1")));
        assertNull(new RunScopes("").verify(one.forEvidence("3", "5", "1", "run-1")));
    }
}
