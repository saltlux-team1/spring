package com.nagalge.global.security;

import org.slf4j.LoggerFactory;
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

/* X-Run-Scope 토큰을 만들고 확인한다. Spring 이 만들고 Spring 이 확인하며, AI 서버는 그대로 전달만 한다.
 * 형식: {작업}/{회사}/{건}/{승인본}/{실행 ID}/{만료 시각(초)}.{HMAC-SHA256 서명} */
@Component
public class RunScopes {
    static final Duration LIFETIME = Duration.ofSeconds(60);

    private final byte[] secret;

    public RunScopes(@Value("${nagalge.internal.run-scope-secret:}") String secret) {

        if (secret.isBlank()) {
            LoggerFactory.getLogger(getClass())
                    .warn("RUN_SCOPE_SECRET 이 없어 임시 키를 씁니다. 서버를 여러 대 켜면 서로의 토큰을 확인하지 못해요.");
            secret = UUID.randomUUID().toString() + UUID.randomUUID();
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /* 이번 실행(runId)에서 이 건의 근거만 찾을 수 있는 토큰 */
    public String forEvidence(String companyId, String handoverId, String documentId, String runId) {

        return issue(new RunScope(RunScope.FIND_EVIDENCE, companyId, handoverId, documentId, runId), Instant.now());
    }

    public String forApprovedEvidence(String companyId, String handoverId, String documentId, String runId) {

        return issue(new RunScope(RunScope.FIND_APPROVED_EVIDENCE, companyId, handoverId, documentId, runId),
                Instant.now());
    }

    /* 서명이 틀리거나 만료됐거나 형식이 다르면 null */
    public RunScope verify(String token) {

        return verify(token, Instant.now());
    }

    /* X-Run-Scope 토큰(내용 + 서명) 발급 */
    String issue(RunScope scope, Instant now) {

        String content = String.join(
                "/",
                scope.action(),
                scope.companyId(),
                scope.handoverId(),
                scope.documentId(),
                scope.runId(),
                String.valueOf(now.plus(LIFETIME).getEpochSecond())
        );

        return content + "." + sign(content);
    }

    /* X-Run-Scope 토큰 검증 */
    RunScope verify(String token, Instant now) {

        int dot = token == null ? -1 : token.lastIndexOf('.');
        if (dot < 0) return null;

        String content = token.substring(0, dot);
        // 서명부터 확인한다. 통과한 내용은 이 클래스가 만든 것이라 형식이 맞다
        if (!MessageDigest.isEqual(sign(content).getBytes(StandardCharsets.UTF_8),
                token.substring(dot + 1).getBytes(StandardCharsets.UTF_8)))
            return null;
        String[] part = content.split("/");
        if (now.getEpochSecond() >= Long.parseLong(part[5]))
            return null;

        return new RunScope(part[0], part[1], part[2], part[3], part[4]);
    }

    /* 내용을 서명 */
    private String sign(String content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));

            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
