package com.nagalge.domain.account.entity;

import java.security.*;
import java.util.*;


public final class Password {
    private Password() {}

    public static String token() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
