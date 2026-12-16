package com.finledger.qa;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end HTTP + RS256 JWT + PostgreSQL 17 integration tests enabling FTC-022 and FTC-025
 * with real signed JWTs issued from /api/v1/auth/login against real ledger.users records.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class FinancialJwtEndToEndTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String ISSUER = "finledger-e2e-issuer";
    private static final String AUDIENCE = "finledger-e2e-api";

    private static final String ADMIN_PWD = UUID.randomUUID().toString();
    private static final String MIGRATION_PWD = UUID.randomUUID().toString();
    private static final String RUNTIME_PWD = UUID.randomUUID().toString();
    private static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17")
            .withDatabaseName("ledger_e2e_jwt")
            .withUsername("finledger")
            .withPassword(ADMIN_PWD)
            .withEnv("PGPASSWORD", ADMIN_PWD)
            .withEnv("MIGRATION_PASSWORD", MIGRATION_PWD)
            .withEnv("RUNTIME_PASSWORD", RUNTIME_PWD)
            .withCopyFileToContainer(MountableFile.forHostPath("ops/provision.sql"), "/provision.sql");

    private static KeyPair keyPair;

    @LocalServerPort
    private int port;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeAll
    static void startDatabaseAndKeys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        keyPair = kpg.generateKeyPair();

        DB.start();
        var provision = DB.execInContainer(
                "psql", "-X", "-U", DB.getUsername(), "-d", DB.getDatabaseName(), "-f", "/provision.sql");
        assertThat(provision.getExitCode()).isZero();

        Flyway.configure()
                .dataSource(DB.getJdbcUrl(), "ledger_migrator", MIGRATION_PWD)
                .defaultSchema("ledger")
                .schemas("ledger")
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @AfterAll
    static void stopDatabase() {
        DB.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        String privPem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("RUNTIME_PASSWORD", () -> RUNTIME_PWD);
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "5000");
        registry.add("finledger.security.jwt.issuer", () -> ISSUER);
        registry.add("finledger.security.jwt.audience", () -> AUDIENCE);
        registry.add("finledger.security.jwt.public-key", () -> pubPem);
        registry.add("finledger.security.jwt.private-key", () -> privPem);
        registry.add("finledger.security.jwt.access-token-ttl", () -> "PT15M");
    }

    private UUID seedUser(String email, String rawPassword, String role) throws Exception {
        UUID id = UUID.randomUUID();
        String hash = passwordEncoder.encode(rawPassword);
        try (var conn = DriverManager.getConnection(DB.getJdbcUrl(), "ledger_migrator", MIGRATION_PWD);
             var ps = conn.prepareStatement("""
                     INSERT INTO ledger.users (id, email, full_name, password_hash, role, status)
                     VALUES (?, ?, 'E2E User', ?, ?, 'ACTIVE')
                     """)) {
            ps.setObject(1, id);
            ps.setString(2, email);
            ps.setString(3, hash);
            ps.setString(4, role);
            ps.executeUpdate();
        }
        return id;
    }

    private String login(String email, String password) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/login"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .build();
        var res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("Login failed for %s: %s", email, res.body()).isEqualTo(200);
        return JSON.readTree(res.body()).get("accessToken").asText();
    }

    private HttpResponse<String> postJson(String path, String jwt, String idempotencyKey, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt);
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return HTTP.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private BigDecimal queryBalance(UUID accountId) throws Exception {
        try (var conn = DriverManager.getConnection(DB.getJdbcUrl(), "ledger_migrator", MIGRATION_PWD);
             var ps = conn.prepareStatement("SELECT balance FROM ledger.accounts WHERE id = ?")) {
            ps.setObject(1, accountId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getBigDecimal(1);
            }
        }
    }

    @Test
    @Ftc(id = "FTC-022", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc022_httpJwtAuthorizationEnforcedBeforeIdempotencyReplay() throws Exception {
        String pwd = "E2E-Password!2026";
        String adminEmail = "adm-022-" + UUID.randomUUID() + "@finledger.local";
        String aliceEmail = "alice-022-" + UUID.randomUUID() + "@finledger.local";
        String bobEmail = "bob-022-" + UUID.randomUUID() + "@finledger.local";

        seedUser(adminEmail, pwd, "ADMIN");
        UUID aliceId = seedUser(aliceEmail, pwd, "CUSTOMER");
        seedUser(bobEmail, pwd, "CUSTOMER");

        String adminJwt = login(adminEmail, pwd);
        String aliceJwt = login(aliceEmail, pwd);
        String bobJwt = login(bobEmail, pwd);

        // Open accounts via real HTTP + JWT
        UUID aliceAcct = UUID.fromString(JSON.readTree(
                postJson("/api/v1/accounts", aliceJwt, null, "{\"type\":\"CUSTOMER_CHECKING\",\"currency\":\"USD\"}")
                        .body()).get("id").asText());
        UUID bobAcct = UUID.fromString(JSON.readTree(
                postJson("/api/v1/accounts", bobJwt, null, "{\"type\":\"CUSTOMER_CHECKING\",\"currency\":\"USD\"}")
                        .body()).get("id").asText());

        // Admin funds Alice with 100.00 USD
        var fundRes = postJson("/api/v1/accounts/" + aliceAcct + "/opening-funding", adminJwt,
                "K-FUND-" + aliceAcct, "{\"amount\":\"100.00\",\"currency\":\"USD\",\"description\":\"seed\"}");
        assertThat(fundRes.statusCode()).isEqualTo(201);

        // Alice executes transfer 50.00 USD -> 201
        String transferBody = "{\"sourceAccountId\":\"" + aliceAcct + "\",\"destinationAccountId\":\"" + bobAcct
                + "\",\"money\":{\"amount\":\"50.00\",\"currency\":\"USD\",\"description\":\"pay\"}}";
        String key = "K-FTC022-" + UUID.randomUUID();
        var first = postJson("/api/v1/transfers", aliceJwt, key, transferBody);
        assertThat(first.statusCode()).isEqualTo(201);
        String txId = JSON.readTree(first.body()).get("transactionId").asText();

        // Active Alice replay returns identical 201 receipt
        var activeReplay = postJson("/api/v1/transfers", aliceJwt, key, transferBody);
        assertThat(activeReplay.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(activeReplay.body()).get("transactionId").asText()).isEqualTo(txId);

        // Suspend Alice in DB -> her unexpired JWT MUST be rejected BEFORE replaying cached receipt
        try (var conn = DriverManager.getConnection(DB.getJdbcUrl(), "ledger_migrator", MIGRATION_PWD);
             var sql = conn.createStatement()) {
            sql.execute("UPDATE ledger.users SET status = 'SUSPENDED' WHERE id = '" + aliceId + "'");
        }
        var suspendedReplay = postJson("/api/v1/transfers", aliceJwt, key, transferBody);
        assertThat(suspendedReplay.statusCode()).isIn(401, 403);
        assertThat(suspendedReplay.body()).doesNotContain(txId);

        // Bob attempting to debit Alice's account with the same key MUST receive 403 Forbidden
        var crossUser = postJson("/api/v1/transfers", bobJwt, key, transferBody);
        assertThat(crossUser.statusCode()).isEqualTo(403);
        assertThat(crossUser.body()).doesNotContain(txId);

        assertThat(queryBalance(aliceAcct)).isEqualByComparingTo("50.00");
        assertThat(queryBalance(bobAcct)).isEqualByComparingTo("50.00");
    }

    @Test
    @Ftc(id = "FTC-025", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc025_httpJwtConcurrentBurstAndAuditSafetyUnderPoolSaturation() throws Exception {
        String pwd = "E2E-Burst!2026";
        String adminEmail = "adm-025-" + UUID.randomUUID() + "@finledger.local";
        String aliceEmail = "alice-025-" + UUID.randomUUID() + "@finledger.local";
        String bobEmail = "bob-025-" + UUID.randomUUID() + "@finledger.local";

        seedUser(adminEmail, pwd, "ADMIN");
        seedUser(aliceEmail, pwd, "CUSTOMER");
        seedUser(bobEmail, pwd, "CUSTOMER");

        String adminJwt = login(adminEmail, pwd);
        String aliceJwt = login(aliceEmail, pwd);
        String bobJwt = login(bobEmail, pwd);

        UUID aliceAcct = UUID.fromString(JSON.readTree(
                postJson("/api/v1/accounts", aliceJwt, null, "{\"type\":\"CUSTOMER_CHECKING\",\"currency\":\"USD\"}")
                        .body()).get("id").asText());
        UUID bobAcct = UUID.fromString(JSON.readTree(
                postJson("/api/v1/accounts", bobJwt, null, "{\"type\":\"CUSTOMER_CHECKING\",\"currency\":\"USD\"}")
                        .body()).get("id").asText());

        assertThat(postJson("/api/v1/accounts/" + aliceAcct + "/opening-funding", adminJwt,
                "K-FUND-A-" + aliceAcct, "{\"amount\":\"1000.00\",\"currency\":\"USD\",\"description\":\"seed\"}")
                .statusCode()).isEqualTo(201);
        assertThat(postJson("/api/v1/accounts/" + bobAcct + "/opening-funding", adminJwt,
                "K-FUND-B-" + bobAcct, "{\"amount\":\"1000.00\",\"currency\":\"USD\",\"description\":\"seed\"}")
                .statusCode()).isEqualTo(201);

        String transferBody = "{\"sourceAccountId\":\"" + aliceAcct + "\",\"destinationAccountId\":\"" + bobAcct
                + "\",\"money\":{\"amount\":\"10.00\",\"currency\":\"USD\",\"description\":\"burst\"}}";

        // 20 concurrent HTTP/JWT requests saturating a 4-connection HikariCP pool: 12 valid (Alice) + 8 unauthorized (Bob)
        List<Integer> statuses = FinancialQaHarness.runConcurrently(20, 20, i -> () -> {
            boolean authorized = (i < 12);
            var res = postJson("/api/v1/transfers", authorized ? aliceJwt : bobJwt,
                    "K-FTC025-" + i + "-" + UUID.randomUUID(), transferBody);
            return res.statusCode();
        });

        assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(12);
        assertThat(statuses.stream().filter(s -> s == 403).count()).isEqualTo(8);
        assertThat(queryBalance(aliceAcct)).isEqualByComparingTo("880.00");
        assertThat(queryBalance(bobAcct)).isEqualByComparingTo("1120.00");
    }
}
