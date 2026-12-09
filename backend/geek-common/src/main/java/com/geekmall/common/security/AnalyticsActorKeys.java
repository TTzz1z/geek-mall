package com.geekmall.common.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

/** Derives opaque actor identifiers with the shared analytics secret. */
public final class AnalyticsActorKeys {
    private static final String ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private AnalyticsActorKeys() {
    }

    public static String user(byte[] secret, long userId) {
        return "u1." + sign(secret, "USER:" + userId);
    }

    public static String visitor(byte[] secret, String visitorId) {
        if (visitorId == null || visitorId.isBlank()) {
            throw new IllegalArgumentException("Visitor ID must not be blank");
        }
        return "v1." + sign(secret, "VISITOR:" + visitorId);
    }

    private static String sign(byte[] secret, String actor) {
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException("Analytics secret must not be empty");
        }

        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            return ENCODER.encodeToString(mac.doFinal(actor.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
