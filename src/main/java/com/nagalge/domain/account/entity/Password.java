package com.nagalge.domain.account.entity;

import java.security.*;
import java.util.*;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class Password {
    private Password() {}

    public static String token() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public static String hash(String password) {
        String salt = token();
        return salt + ":" + HexFormat.of().formatHex(derive(password, salt));
    }

    static boolean verify(String password, String stored) {
        String[] parts = stored.split(":");
        return MessageDigest.isEqual(derive(password, parts[0]), HexFormat.of().parseHex(parts[1]));
    }

    private static byte[] derive(String password, String salt) {
        PBEKeySpec spec =
                new PBEKeySpec(password.toCharArray(), HexFormat.of().parseHex(salt), 600000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec)
                    .getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally {
            spec.clearPassword();
        }
    }
}
