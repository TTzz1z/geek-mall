package com.geekmall.common.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AnalyticsActorKeysTest {
    private static final byte[] SECRET = {0, 127, (byte) 128, (byte) 255, 32};

    @Test
    void derivesUserKeysFromDecimalIds() {
        assertThat(AnalyticsActorKeys.user(SECRET, 42))
                .isEqualTo("u1.9FWU1wJHwMjxPJypIP1w-RntlpNIUyjECcbluP_41eU");
        assertThat(AnalyticsActorKeys.user(SECRET, Long.MIN_VALUE))
                .isEqualTo("u1.4wiAvuwsSwVr7GCxeSpChOwCnmXGAT4ak8mp81USAu0");
    }

    @Test
    void derivesVisitorKeysInTheirOwnNamespaceAndPreservesUtf8() {
        assertThat(AnalyticsActorKeys.visitor(SECRET, "42"))
                .isEqualTo("v1.XdwvxynrhJ2_wE6xtllg2iR7GpvQJtpMHE1N2wHtx08");
        assertThat(AnalyticsActorKeys.visitor(SECRET, " v-访客 "))
                .isEqualTo("v1.H4qGvpefiv1nLBdoJ8gihcFgb-KgXbnwnrONdthn7U4");
    }

    @Test
    void usesTheSuppliedSecretForEachCall() {
        byte[] otherSecret = {1};
        assertThat(AnalyticsActorKeys.user(otherSecret, 42)).isNotEqualTo(AnalyticsActorKeys.user(SECRET, 42));
        assertThat(AnalyticsActorKeys.visitor(otherSecret, "42")).isNotEqualTo(AnalyticsActorKeys.visitor(SECRET, "42"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void rejectsMissingSecrets(byte[] secret) {
        assertThrows(IllegalArgumentException.class, () -> AnalyticsActorKeys.user(secret, 42));
        assertThrows(IllegalArgumentException.class, () -> AnalyticsActorKeys.visitor(secret, "visitor"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\r\n", "\u2003"})
    void rejectsMissingVisitorIds(String visitorId) {
        assertThrows(IllegalArgumentException.class, () -> AnalyticsActorKeys.visitor(SECRET, visitorId));
    }
}
