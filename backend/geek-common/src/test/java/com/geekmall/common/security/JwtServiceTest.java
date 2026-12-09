package com.geekmall.common.security;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JwtServiceTest {
    private static final String SECRET = "unit-test-secret-must-have-at-least-thirty-two-bytes";
    private static final String ISSUER = "geek-mall-test";
    private static final AuthPrincipal CUSTOMER = new AuthPrincipal(9, "customer", "USER", null, null,
            Set.of("USER"), Set.of());

    private final JwtService jwtService = new JwtService(SECRET, ISSUER);

    @Test
    void preservesAudiencePermissionsAndMerchantIdentity() {
        AuthPrincipal source = new AuthPrincipal(8, "merchant-a", "BACKOFFICE", 2001L, 3001L,
                Set.of("MERCHANT"), Set.of("merchant:order:view"));

        AuthPrincipal parsed = jwtService.parse(jwtService.issue(source, Duration.ofMinutes(5)));

        assertThat(parsed.userId()).isEqualTo(8);
        assertThat(parsed.audience()).isEqualTo("BACKOFFICE");
        assertThat(parsed.merchantId()).isEqualTo(2001L);
        assertThat(parsed.hasPermission("merchant:order:view")).isTrue();
    }

    @Test
    void parsesIssuedTokenWithTheSamePrincipalAndItsSignedExpiration() {
        Duration ttl = Duration.ofMinutes(5);
        Instant earliestExpiration = Instant.now().plus(ttl).truncatedTo(ChronoUnit.SECONDS);
        String token = jwtService.issue(CUSTOMER, ttl);
        Instant latestExpiration = Instant.now().plus(ttl).truncatedTo(ChronoUnit.SECONDS);

        VerifiedAccess verified = jwtService.parseVerified(token);
        assertThat(verified.principal()).isEqualTo(CUSTOMER).isEqualTo(jwtService.parse(token));
        assertThat(verified.expiresAt()).isBetween(earliestExpiration, latestExpiration);
    }

    @Test
    void returnsTheExactExpirationClaim() {
        Instant expiration = Instant.now().plusSeconds(73).truncatedTo(ChronoUnit.SECONDS);
        String token = customerToken().expiration(Date.from(expiration)).compact();

        assertThat(jwtService.parseVerified(token)).isEqualTo(new VerifiedAccess(CUSTOMER, expiration));
    }

    @Test
    void rejectsExpiredCredentialsOnBothParsingPaths() {
        assertRejectedByBoth(ExpiredJwtException.class, jwtService.issue(CUSTOMER, Duration.ofMinutes(-5)));
    }

    @Test
    void rejectsCredentialsFromAnUnexpectedIssuer() {
        String token = new JwtService(SECRET, "another-issuer").issue(CUSTOMER, Duration.ofMinutes(5));
        assertRejectedByBoth(IncorrectClaimException.class, token);
    }

    @Test
    void rejectsCredentialsWithAnInvalidSignature() {
        JwtService otherSigner = new JwtService("another-secret-with-at-least-thirty-two-bytes-long", ISSUER);
        assertRejectedByBoth(SignatureException.class, otherSigner.issue(CUSTOMER, Duration.ofMinutes(5)));
    }

    @Test
    void rejectsMalformedCredentialsOnBothParsingPaths() {
        assertRejectedByBoth(MalformedJwtException.class, "not-a-jwt");
    }

    @Test
    void requiresExpirationForVerifiedAccessAndKeepsLegacyParsingCompatible() {
        String token = customerToken().compact();

        assertThat(jwtService.parse(token)).isEqualTo(CUSTOMER);
        assertThrows(MalformedJwtException.class, () -> jwtService.parseVerified(token));
    }

    private static JwtBuilder customerToken() {
        return Jwts.builder().issuer(ISSUER).subject("9").audience().add("USER").and()
                .claim("username", "customer").claim("merchantId", 0L).claim("shopId", 0L)
                .claim("roles", Set.of("USER"))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)));
    }

    private void assertRejectedByBoth(Class<? extends JwtException> type, String token) {
        assertThrows(type, () -> jwtService.parse(token));
        assertThrows(type, () -> jwtService.parseVerified(token));
    }
}
