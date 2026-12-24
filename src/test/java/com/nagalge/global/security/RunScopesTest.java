package com.nagalge.global.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class RunScopesTest {
    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000);

    private final RunScopes scopes = new RunScopes("test-secret");
    private final RunScope scope = new RunScope(RunScope.FIND_EVIDENCE, "3", "5", "1", "run-1");

    @Test
    void 만든_토큰은_60초_동안만_맞다() {
        String token = scopes.issue(scope, NOW);
        assertEquals(scope, scopes.verify(token, NOW));
        assertEquals(scope, scopes.verify(token, NOW.plusSeconds(59)));
        assertNull(scopes.verify(token, NOW.plusSeconds(60)));
    }

    @Test
    void 내용이나_서명을_바꾸면_거절한다() {
        String token = scopes.issue(scope, NOW);
        assertNull(scopes.verify(token.replace("/3/5/", "/3/6/"), NOW));
        assertNull(scopes.verify(token.substring(0, token.length() - 1), NOW));
        assertNull(new RunScopes("other-secret").verify(token, NOW));
    }

    @Test
    void 형식이_다르면_거절한다() {
        for (String token : new String[]{null, "", ".", "test", "beta-answer:3:5:run", "a/b.c"}) {
            assertNull(scopes.verify(token, NOW));
        }
    }

    @Test
    void 키가_없으면_서버마다_다른_임시_키를_쓴다() {
        RunScopes one = new RunScopes("");
        assertNotNull(one.verify(one.forEvidence("3", "5", "1", "run-1")));
        assertNull(new RunScopes("").verify(one.forEvidence("3", "5", "1", "run-1")));
    }
}
