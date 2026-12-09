package com.geekmall.common.security;

import java.time.Instant;

public record VerifiedAccess(AuthPrincipal principal, Instant expiresAt) {
}
