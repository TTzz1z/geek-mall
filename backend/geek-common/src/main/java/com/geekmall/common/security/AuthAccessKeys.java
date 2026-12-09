package com.geekmall.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Redis key helpers for disabled users and revoked access tokens. */
public final class AuthAccessKeys {
    public static final String DISABLED_USER_PREFIX = "auth:user:disabled:";
    private static final String REVOKED_TOKEN_PREFIX = "auth:token:revoked:";

    private AuthAccessKeys() {}

    public static String disabledUserKey(long userId) {
        return DISABLED_USER_PREFIX + userId;
    }

    public static String revokedTokenKey(String accessToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.UTF_8));
            return REVOKED_TOKEN_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
