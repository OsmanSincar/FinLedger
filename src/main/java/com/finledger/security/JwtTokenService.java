package com.finledger.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.stereotype.Service;

/**
 * Issues RS256 signed JWTs using an externalized RSA PKCS#8 private key.
 * Fails closed when no signing key is configured.
 */
@Service
public class JwtTokenService {
    private final JwtSecurityProperties properties;
    private final RSAPrivateKey privateKey;

    public JwtTokenService(JwtSecurityProperties properties) {
        this.properties = properties;
        String pem = resolvePrivateKeyMaterial(properties);
        this.privateKey = pem == null ? null : parseRsaPrivateKey(pem);
    }

    public record IssuedToken(String accessToken, String tokenType, long expiresInSeconds) {}

    public IssuedToken issue(UUID userId, FinancialRole role) {
        if (privateKey == null) {
            throw new IllegalStateException("JWT signing key is not configured");
        }
        if (properties.issuer() == null || properties.issuer().isBlank()
                || properties.audience() == null || properties.audience().isBlank()) {
            throw new IllegalStateException("JWT issuer and audience must be configured");
        }
        Duration ttl = properties.effectiveAccessTokenTtl();
        Instant now = Instant.now();
        Instant exp = now.plus(ttl);
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .jwtID(UUID.randomUUID().toString())
                    .subject(userId.toString())
                    .issuer(properties.issuer().trim())
                    .audience(List.of(properties.audience().trim()))
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(exp))
                    .claim("roles", List.of(role.name()))
                    .build();
            SignedJWT signed = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
            signed.sign(new RSASSASigner(privateKey));
            return new IssuedToken(signed.serialize(), "Bearer", ttl.toSeconds());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign JWT", ex);
        }
    }

    private static String resolvePrivateKeyMaterial(JwtSecurityProperties properties) {
        if (properties.hasInlinePrivateKey()) {
            return properties.privateKey();
        }
        if (properties.hasPrivateKeyLocation()) {
            try {
                return properties.privateKeyLocation().getContentAsString(StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to read JWT private key from configured location", ex);
            }
        }
        return null;
    }

    public static RSAPrivateKey parseRsaPrivateKey(String rawPemOrBase64) {
        try {
            String sanitized = rawPemOrBase64
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(sanitized);
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            return (RSAPrivateKey) keyFactory.generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid RSA PKCS#8 private key configuration", ex);
        }
    }
}
