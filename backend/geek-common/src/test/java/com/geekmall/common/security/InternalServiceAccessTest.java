package com.geekmall.common.security;

import com.geekmall.common.api.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InternalServiceAccessTest {
    private static final String KEY = "fixed-test-key";

    @Test
    void comparesExactCredentialsAndCanBeReusedAfterFailures() {
        InternalServiceAccess.Verifier verifier = InternalServiceAccess.verifier(KEY);
        verifier.require(KEY);
        InternalServiceAccess.require(KEY, KEY);

        for (String wrongKey : new String[]{"Fixed-test-key", "fixed-test-kex", "fixed-test-keys", KEY + " "}) {
            assertErrorCode("AU40304", () -> verifier.require(wrongKey));
            assertErrorCode("AU40304", () -> InternalServiceAccess.require(wrongKey, KEY));
        }

        verifier.require(KEY);
        InternalServiceAccess.require(" " + KEY, " " + KEY);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\r\n", "\u2003"})
    void reportsMissingConfigurationBeforeCheckingProvidedKey(String configured) {
        assertErrorCode("AU50304", () -> InternalServiceAccess.verifier(configured));
        assertErrorCode("AU50304", () -> InternalServiceAccess.require(null, configured));
        assertErrorCode("AU50304", () -> InternalServiceAccess.require(KEY, configured));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\r\n", "\u2003"})
    void rejectsMissingProvidedKeys(String provided) {
        assertErrorCode("AU40304", () -> InternalServiceAccess.verifier(KEY).require(provided));
        assertErrorCode("AU40304", () -> InternalServiceAccess.require(provided, KEY));
    }

    @Test
    void enforcesTheLimitOnUtf8BytesForBothKeys() {
        for (String boundary : new String[]{"a".repeat(256), "\u00e9".repeat(128), "\ud83d\ude00".repeat(64)}) {
            String tooLong = boundary + "a";
            InternalServiceAccess.Verifier verifier = InternalServiceAccess.verifier(boundary);
            verifier.require(boundary);
            InternalServiceAccess.require(boundary, boundary);

            assertErrorCode("AU40304", () -> verifier.require(tooLong));
            assertErrorCode("AU40304", () -> InternalServiceAccess.require(tooLong, boundary));
            assertErrorCode("AU50304", () -> InternalServiceAccess.verifier(tooLong));
            assertErrorCode("AU50304", () -> InternalServiceAccess.require(tooLong, tooLong));
        }
    }

    @Test
    void rejectsMalformedUnicodeInsteadOfMatchingReplacementBytes() {
        String malformed = "key-\ud800";
        assertErrorCode("AU50304", () -> InternalServiceAccess.verifier(malformed));
        assertErrorCode("AU40304", () -> InternalServiceAccess.verifier("key-?").require(malformed));
        assertErrorCode("AU40304", () -> InternalServiceAccess.require(malformed, "key-?"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t", InternalServiceAccess.PLACEHOLDER_KEY, "change-internal-service-key"})
    void startupGuardRejectsKnownPlaceholders(String configured) {
        assertThat(InternalServiceAccess.isPlaceholder(configured)).isTrue();
        assertThrows(IllegalStateException.class, () -> InternalServiceAccess.requireConfiguredNonPlaceholder(configured));
    }

    @Test
    void supportsRealSecretsAndRetainsLocalPlaceholderCompatibility() {
        assertThat(InternalServiceAccess.isPlaceholder(KEY)).isFalse();
        InternalServiceAccess.requireConfiguredNonPlaceholder(KEY);
        InternalServiceAccess.require(InternalServiceAccess.PLACEHOLDER_KEY, InternalServiceAccess.PLACEHOLDER_KEY);
    }

    private static void assertErrorCode(String code, Runnable action) {
        assertThat(assertThrows(BusinessException.class, action::run).code()).isEqualTo(code);
    }
}
