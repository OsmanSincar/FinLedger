package com.finledger.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * Externalized JWT verification and signing configuration.
 * Never holds hardcoded keys or secrets.
 */
@ConfigurationProperties(prefix = "finledger.security.jwt")
public record JwtSecurityProperties(
        String issuer,
        String audience,
        String publicKey,
        Resource publicKeyLocation,
        String privateKey,
        Resource privateKeyLocation,
        Duration accessTokenTtl) {

    public Duration effectiveAccessTokenTtl() {
        if (accessTokenTtl == null || accessTokenTtl.isNegative() || accessTokenTtl.isZero()) {
            return Duration.ofMinutes(15);
        }
        return accessTokenTtl;
    }

    public boolean hasInlinePublicKey() {
        return publicKey != null && !publicKey.isBlank();
    }

    public boolean hasPublicKeyLocation() {
        return publicKeyLocation != null && publicKeyLocation.exists();
    }

    public boolean hasInlinePrivateKey() {
        return privateKey != null && !privateKey.isBlank();
    }

    public boolean hasPrivateKeyLocation() {
        return privateKeyLocation != null && privateKeyLocation.exists();
    }
}
