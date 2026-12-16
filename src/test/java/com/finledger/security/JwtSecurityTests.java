package com.finledger.security;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JwtSecurityTests {
    private static final String ISSUER = "finledger-test-issuer";
    private static final String AUDIENCE = "finledger-test-api";

    private static final String ADMIN_PWD = UUID.randomUUID().toString();
    private static final String MIGRATION_PWD = UUID.randomUUID().toString();
    private static final String RUNTIME_PWD = UUID.randomUUID().toString();
    private static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17")
            .withDatabaseName("ledger_jwt_test")
            .withUsername("finledger")
            .withPassword(ADMIN_PWD)
            .withEnv("PGPASSWORD", ADMIN_PWD)
            .withEnv("MIGRATION_PASSWORD", MIGRATION_PWD)
            .withEnv("RUNTIME_PASSWORD", RUNTIME_PWD)
            .withCopyFileToContainer(MountableFile.forHostPath("ops/provision.sql"), "/provision.sql");

    private static KeyPair trustedKeys;
    private static KeyPair untrustedKeys;

    @BeforeAll
    static void startInfrastructureAndGenerateEphemeralKeys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        trustedKeys = kpg.generateKeyPair();
        untrustedKeys = kpg.generateKeyPair();

        DB.start();
        var provision = DB.execInContainer(
                "psql", "-X", "-U", DB.getUsername(), "-d", DB.getDatabaseName(), "-f", "/provision.sql");
        assertThat(provision.getExitCode()).isZero();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        String pemPublicKey = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(trustedKeys.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("RUNTIME_PASSWORD", () -> RUNTIME_PWD);
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("finledger.security.jwt.issuer", () -> ISSUER);
        registry.add("finledger.security.jwt.audience", () -> AUDIENCE);
        registry.add("finledger.security.jwt.public-key", () -> pemPublicKey);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtDecoder jwtDecoder;

    @Autowired
    private FinancialJwtAuthenticationConverter jwtConverter;

    @Autowired
    private RoleGuardProbe roleGuardProbe;

    @TestConfiguration
    static class MethodSecurityProbeConfig {
        @Bean
        RoleGuardProbe roleGuardProbe() {
            return new RoleGuardProbe();
        }
    }

    static class RoleGuardProbe {
        @PreAuthorize("hasRole('CUSTOMER')")
        String customerOnly() {
            return "customer-ok";
        }

        @PreAuthorize("hasRole('ADMIN')")
        String adminOnly() {
            return "admin-ok";
        }

        @PreAuthorize("hasRole('AUDITOR')")
        String auditorOnly() {
            return "auditor-ok";
        }
    }

    private static String signToken(
            KeyPair keyPair,
            String subject,
            String issuer,
            List<String> audience,
            Instant expiresAt,
            List<String> roles) throws Exception {
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(Instant.now().minusSeconds(5)));
        if (subject != null) {
            builder.subject(subject);
        }
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience(audience);
        }
        if (expiresAt != null) {
            builder.expirationTime(Date.from(expiresAt));
        }
        if (roles != null) {
            builder.claim("roles", roles);
        }
        SignedJWT signed = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), builder.build());
        signed.sign(new RSASSASigner((RSAPrivateKey) keyPair.getPrivate()));
        return signed.serialize();
    }

    @Test
    void validJwtMapsTypedPrincipalAndAllFinancialRolesWithoutRetainingCredentials() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = signToken(trustedKeys, userId.toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("CUSTOMER", "AUDITOR"));

        Jwt jwt = jwtDecoder.decode(token);
        var auth = jwtConverter.convert(jwt);

        assertThat(auth).isInstanceOf(FinancialAuthenticationToken.class);
        assertThat(auth.isAuthenticated()).isTrue();
        assertThat(auth.getCredentials()).isNull();
        assertThat(auth.getName()).isEqualTo(userId.toString());

        AuthenticatedPrincipal principal = ((FinancialAuthenticationToken) auth).getPrincipal();
        assertThat(principal.userId()).isEqualTo(userId);
        assertThat(principal.isCustomer()).isTrue();
        assertThat(principal.isAuditor()).isTrue();
        assertThat(principal.isAdmin()).isFalse();
        assertThat(principal.tokenId()).isNotBlank();
        assertThat(principal.expiresAt()).isAfter(Instant.now());
        assertThat(auth.getAuthorities())
                .extracting("authority")
                .containsExactlyInAnyOrder("ROLE_CUSTOMER", "ROLE_AUDITOR");
    }

    @Test
    void methodSecurityEnforcesCustomerAdminAndAuditorBoundaries() throws Exception {
        UUID adminId = UUID.randomUUID();
        String adminToken = signToken(trustedKeys, adminId.toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("ADMIN"));
        try {
            SecurityContextHolder.getContext().setAuthentication(jwtConverter.convert(jwtDecoder.decode(adminToken)));
            assertThat(roleGuardProbe.adminOnly()).isEqualTo("admin-ok");
            assertThrows(AccessDeniedException.class, () -> roleGuardProbe.customerOnly());
            assertThrows(AccessDeniedException.class, () -> roleGuardProbe.auditorOnly());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void rejectsExpiredWrongKeyWrongIssuerWrongAudienceMissingExpMalformedAndUnknownRole() throws Exception {
        UUID userId = UUID.randomUUID();

        String expired = signToken(trustedKeys, userId.toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().minusSeconds(120), List.of("CUSTOMER"));
        String wrongKey = signToken(untrustedKeys, userId.toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("CUSTOMER"));
        String wrongIssuer = signToken(trustedKeys, userId.toString(), "evil-issuer", List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("CUSTOMER"));
        String wrongAudience = signToken(trustedKeys, userId.toString(), ISSUER, List.of("wrong-api"),
                Instant.now().plusSeconds(300), List.of("CUSTOMER"));
        String missingExp = signToken(trustedKeys, userId.toString(), ISSUER, List.of(AUDIENCE),
                null, List.of("CUSTOMER"));
        String unknownRole = signToken(trustedKeys, userId.toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("SUPERADMIN"));
        String nonUuidSub = signToken(trustedKeys, "not-a-uuid", ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("CUSTOMER"));

        for (String badToken : List.of(expired, wrongKey, wrongIssuer, wrongAudience, missingExp, "not.a.jwt")) {
            assertThrows(JwtException.class, () -> jwtDecoder.decode(badToken));
            var result = mockMvc.perform(get("/private")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + badToken))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                    .andExpect(content().json("{\"error\":\"unauthorized\",\"message\":\"Authentication failed\"}"))
                    .andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .doesNotContain("issuer", "audience", "signature", "expired", "RSA", "Exception");
        }

        assertThrows(InvalidBearerTokenException.class, () -> jwtConverter.convert(jwtDecoder.decode(unknownRole)));
        assertThrows(InvalidBearerTokenException.class, () -> jwtConverter.convert(jwtDecoder.decode(nonUuidSub)));

        mockMvc.perform(get("/private").header(HttpHeaders.AUTHORIZATION, "Bearer " + unknownRole))
                .andExpect(status().isUnauthorized())
                .andExpect(content().json("{\"error\":\"unauthorized\",\"message\":\"Authentication failed\"}"));
    }

    @Test
    void preservesPublicEndpointsDefaultDenyStatelessSessionsAndCsrfPolicy() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        mockMvc.perform(get("/api/v1/system/info"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        // Valid JWT on unapproved route still hits default-deny (403) with sanitized body and no session cookie
        String validToken = signToken(trustedKeys, UUID.randomUUID().toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("ADMIN"));
        mockMvc.perform(get("/private").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(content().json("{\"error\":\"forbidden\",\"message\":\"Access denied\"}"));

        // Stateless CSRF disabled: POST with invalid Bearer token fails at JWT auth (401), not CSRF (403)
        mockMvc.perform(post("/private").header(HttpHeaders.AUTHORIZATION, "Bearer invalid.token.value"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void failClosedDecoderRejectsTokensWhenNoPublicKeyIsConfigured() throws Exception {
        var config = new JwtDecoderConfiguration();
        JwtDecoder failClosed = config.jwtDecoder(new JwtSecurityProperties(ISSUER, AUDIENCE, "", null));
        String token = signToken(trustedKeys, UUID.randomUUID().toString(), ISSUER, List.of(AUDIENCE),
                Instant.now().plusSeconds(300), List.of("CUSTOMER"));
        assertThrows(JwtException.class, () -> failClosed.decode(token));
        assertThat(trustedKeys.getPublic()).isInstanceOf(RSAPublicKey.class);
    }
}
