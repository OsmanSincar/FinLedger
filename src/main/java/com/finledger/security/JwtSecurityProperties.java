package com.finledger.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * Externalized JWT verification configuration.
 * Never holds signing private keys or hardcoded secrets.
 */
@ConfigurationProperties(prefix = "finledger.security.jwt")
public record JwtSecurityProperties(
        String issuer,
        String audience,
        String publicKey,
        Resource publicKeyLocation) {

    public boolean hasInlinePublicKey() {
        return publicKey != null && !publicKey.isBlank();
    }

    public boolean hasPublicKeyLocation() {
        return publicKeyLocation != null && publicKeyLocation.exists();
    }
}
