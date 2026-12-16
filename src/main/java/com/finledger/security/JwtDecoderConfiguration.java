package com.finledger.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Configures RS256 JWT verification from externalized public key material.
 * Fails closed (rejects all bearer tokens) when no verification key is configured.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JwtSecurityProperties.class)
public class JwtDecoderConfiguration {
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    @Bean
    public JwtDecoder jwtDecoder(JwtSecurityProperties properties) {
        String pem = resolveKeyMaterial(properties);
        if (pem == null) {
            return token -> {
                throw new JwtException("JWT verification key is not configured");
            };
        }
        RSAPublicKey publicKey = parseRsaPublicKey(pem);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(buildValidator(properties));
        return decoder;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public FinancialJwtAuthenticationConverter financialJwtAuthenticationConverter(UserAuthRepository userAuthRepository) {
        return new FinancialJwtAuthenticationConverter(userAuthRepository);
    }

    public static OAuth2TokenValidator<Jwt> buildValidator(JwtSecurityProperties properties) {
        if (properties.issuer() == null || properties.issuer().isBlank()) {
            throw new IllegalStateException("finledger.security.jwt.issuer must be configured");
        }
        if (properties.audience() == null || properties.audience().isBlank()) {
            throw new IllegalStateException("finledger.security.jwt.audience must be configured");
        }
        OAuth2TokenValidator<Jwt> timestampValidator = new JwtTimestampValidator(CLOCK_SKEW);
        OAuth2TokenValidator<Jwt> requireExpiration = jwt -> {
            if (jwt.getExpiresAt() == null) {
                return OAuth2TokenValidatorResult.failure(
                        new OAuth2Error("invalid_token", "Missing required exp claim", null));
            }
            return OAuth2TokenValidatorResult.success();
        };
        OAuth2TokenValidator<Jwt> issuerValidator = new JwtIssuerValidator(properties.issuer().trim());
        String expectedAudience = properties.audience().trim();
        OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
            List<String> audiences = jwt.getAudience();
            if (audiences != null && audiences.contains(expectedAudience)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Token audience is invalid", null));
        };
        return new DelegatingOAuth2TokenValidator<>(
                timestampValidator,
                requireExpiration,
                issuerValidator,
                audienceValidator);
    }

    private static String resolveKeyMaterial(JwtSecurityProperties properties) {
        if (properties.hasInlinePublicKey()) {
            return properties.publicKey();
        }
        if (properties.hasPublicKeyLocation()) {
            try {
                return properties.publicKeyLocation().getContentAsString(StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to read JWT public key from configured location", ex);
            }
        }
        return null;
    }

    public static RSAPublicKey parseRsaPublicKey(String rawPemOrBase64) {
        try {
            String sanitized = rawPemOrBase64
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(sanitized);
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            return (RSAPublicKey) keyFactory.generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid RSA X.509 SPKI public key configuration", ex);
        }
    }
}
