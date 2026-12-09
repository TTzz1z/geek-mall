package com.geekmall.common.security;

import com.geekmall.common.api.BusinessException;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Shared check for service-to-service {@code X-Internal-Key}.
 */
public final class InternalServiceAccess {
    public static final String PLACEHOLDER_KEY = "CHANGE_ME_INTERNAL_SERVICE_KEY";
    private static final int MAX_KEY_BYTES = 256;

    private InternalServiceAccess() {
    }

    public static void require(String provided, String configured) {
        verifier(configured).require(provided);
    }

    public static Verifier verifier(String configured) {
        return new Verifier(configured);
    }

    public static boolean isPlaceholder(String configured) {
        return configured == null || configured.isBlank()
                || PLACEHOLDER_KEY.equals(configured)
                || "change-internal-service-key".equals(configured);
    }

    public static void requireConfiguredNonPlaceholder(String configured) {
        if (isPlaceholder(configured)) {
            throw new IllegalStateException(
                    "geek.internal-key must not be blank or '" + PLACEHOLDER_KEY
                            + "'. Set INTERNAL_SERVICE_KEY in compose/.env.");
        }
    }

    public static final class Verifier {
        private final byte[] configuredDigest;

        private Verifier(String configured) {
            String message = configured == null || configured.isBlank() ? "内部服务密钥未配置" : "内部服务密钥配置无效";
            this.configuredDigest = keyDigest(configured, "AU50304", message);
        }

        public void require(String provided) {
            String message = "内部服务凭证无效";
            byte[] providedDigest = keyDigest(provided, "AU40304", message);
            if (!MessageDigest.isEqual(configuredDigest, providedDigest)) {
                throw new BusinessException("AU40304", message);
            }
        }
    }

    private static byte[] keyDigest(String value, String errorCode, String errorMessage) {
        if (value == null || value.length() > MAX_KEY_BYTES || value.isBlank()) {
            throw new BusinessException(errorCode, errorMessage);
        }

        try {
            // Reject malformed input instead of hashing replacement bytes shared by distinct strings.
            ByteBuffer utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            if (utf8.remaining() > MAX_KEY_BYTES) {
                throw new BusinessException(errorCode, errorMessage);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(utf8);
            return digest.digest();
        } catch (CharacterCodingException exception) {
            throw new BusinessException(errorCode, errorMessage);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
