package com.geekmall.common.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthAccessKeysTest {
    @Test
    void preservesDisabledUserKeyFormat() {
        assertThat(AuthAccessKeys.disabledUserKey(42)).isEqualTo("auth:user:disabled:42");
    }

    @Test
    void matchesGatewayAndAuthSystemRevocationKeyFormat() {
        assertThat(AuthAccessKeys.revokedTokenKey("header.payload.signature"))
                .isEqualTo("auth:token:revoked:256d04db4e5e4ac308751ed0885b722b758630567c53a7125ed9fbd068e5c3f6");
    }

    @Test
    void hashesTheExactUtf8Bytes() {
        assertThat(AuthAccessKeys.revokedTokenKey(" token-令牌 "))
                .isEqualTo("auth:token:revoked:a1098547a9a50859de59483cd0146853d83a06428d3c4e160f45e30cb7b3fcaa");
    }
}
