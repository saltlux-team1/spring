package com.nagalge.domain.account.service;

import com.nagalge.domain.account.entity.Invitation;
import com.nagalge.domain.account.entity.Password;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 초대 링크의 토큰을 만든다. 초대 표에는 해시만 있어, 메일을 보낼 때 초대 번호와 보낸 시각으로 같은 토큰을 다시 만든다 */
@Component
public class InviteTokens {
    private final byte[] secret;

    public InviteTokens(@Value("${nagalge.invite.secret:}") String secret) {
        if (secret.isBlank()) {
            LoggerFactory.getLogger(getClass())
                    .warn("nagalge.invite.secret이 없어 임시 키를 씁니다. 서버를 다시 켜면 보내기 전 초대 메일의 링크가 맞지 않아요.");
            secret = Password.token();
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public String token(Invitation invitation) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String message = invitation.id() + "/" + invitation.sent.toInstant();
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
