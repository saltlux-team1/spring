package com.nagalge.global.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** X-Run-Scope 형식: {작업}/{회사}/{건}/{대상 ID}/{실행 ID}/{만료 시각(초)}.{HMAC-SHA256 서명} */
@Slf4j
@Component
public class RunScopes {
    static final Duration LIFETIME = Duration.ofSeconds(60);

    private final byte[] secret;
    private final byte[] extractionSecret;

    public RunScopes(String secret) {
        this(secret, "");
    }

    @Autowired
    public RunScopes(@Value("${nagalge.internal.run-scope-secret:}") String secret,
                     @Value("${nagalge.internal.graph-extraction-scope-secret:}") String extractionSecret) {
        if (secret.isBlank()) {
            log.warn("RUN_SCOPE_SECRET 이 없어 임시 키를 씁니다. 서버를 여러 대 켜면 서로의 토큰을 확인하지 못해요.");
            secret = UUID.randomUUID().toString() + UUID.randomUUID();
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.extractionSecret = extractionSecret.isBlank() ? null : extractionSecret.getBytes(StandardCharsets.UTF_8);
    }

    /** 이번 실행(runId)에서 이 건의 근거만 찾을 수 있는 토큰 */
    public String forEvidence(String companyId, String handoverId, String documentId, String runId) {

        return issue(new RunScope(RunScope.FIND_EVIDENCE, companyId, handoverId, documentId, runId), Instant.now());
    }

    public String forApprovedEvidence(String companyId, String handoverId, String documentId, String runId) {

        return issue(new RunScope(RunScope.FIND_APPROVED_EVIDENCE, companyId, handoverId, documentId, runId),
                Instant.now());
    }

    /* IAPI-011: 닫힌 건의 AI 호출 기록만 지울 수 있는 토큰 */
    public String forTraceDeletion(String companyId, String handoverId, String runId) {
        return issue(new RunScope(RunScope.DELETE_TRACES, companyId, handoverId, "0", runId), Instant.now());
    }

    /* IAPI-002의 자료 ID를 서명한다. 근거 조회용 키는 Spring에서만 사용한다. */
    public String forGraphExtraction(String companyId, String handoverId, String materialId) {
        if (extractionSecret == null || MessageDigest.isEqual(secret, extractionSecret)) {
            throw new IllegalStateException("Configure a separate GRAPH_EXTRACTION_SCOPE_SECRET");
        }
        var scope = new RunScope("extract_graph", companyId, handoverId, materialId, UUID.randomUUID().toString());
        return issue(scope, Instant.now(), extractionSecret);
    }

    /** 서명이 틀리거나 만료됐거나 형식이 다르면 null */
    public RunScope verify(String token) {

        return verify(token, Instant.now());
    }

    /* X-Run-Scope 토큰(내용 + 서명) 발급 */
    String issue(RunScope scope, Instant now) {
        return issue(scope, now, secret);
    }

    private static String issue(RunScope scope, Instant now, byte[] key) {
        String content = String.join(
                "/",
                scope.action(),
                scope.companyId(),
                scope.handoverId(),
                scope.documentId(),
                scope.runId(),
                String.valueOf(now.plus(LIFETIME).getEpochSecond())
        );

        return content + "." + sign(content, key);
    }

    /* X-Run-Scope 토큰 검증 */
    RunScope verify(String token, Instant now) {

        int dot = token == null ? -1 : token.lastIndexOf('.');
        if (dot < 0) return null;

        String content = token.substring(0, dot);
        byte[] signature = token.substring(dot + 1).getBytes(StandardCharsets.UTF_8);
        byte[] expected = sign(content, secret).getBytes(StandardCharsets.UTF_8);
        // 서명부터 확인한다. 통과한 내용은 이 클래스가 만든 것이라 형식이 맞다
        if (!MessageDigest.isEqual(expected, signature)) return null;

        String[] parts = content.split("/");
        long expiresAt = Long.parseLong(parts[5]);
        if (now.getEpochSecond() >= expiresAt) return null;

        return new RunScope(parts[0], parts[1], parts[2], parts[3], parts[4]);
    }

    /* 내용을 서명 */
    private static String sign(String content, byte[] key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));

            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
