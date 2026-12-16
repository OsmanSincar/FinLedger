package com.finledger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FinledgerApplicationTests {
    @Test
    void financialRoutesRejectAnonymousRequestsBeforeJwtIntegration() throws Exception {
        for (String target : java.util.List.of("/api/v1/accounts", "/api/v1/transfers",
                "/api/v1/transactions/" + UUID.randomUUID(), "/api/v1/reconciliation/runs")) {
            var response = request("GET", target);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(UUID.fromString(response.headers().firstValue("X-Correlation-Id").orElseThrow())).isNotNull();
            assertThat(JSON.readTree(response.body()).get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        }
        assertThat(request("POST", "/api/v1/transfers").statusCode()).isEqualTo(401);
    }

    @Test
    void prometheusRequiresDedicatedCredentials(@TempDir Path directory) throws Exception {
        String password = UUID.randomUUID().toString();
        Path file = Files.writeString(directory.resolve("scrape-password"), password);
        try (var monitoring = boot("--spring.profiles.active=test,monitoring", "--server.port=0",
                "--finledger.monitoring.password-file=" + file)) {
            String port = monitoring.getEnvironment().getRequiredProperty("local.server.port");
            URI uri = URI.create("http://127.0.0.1:" + port + "/actuator/prometheus");
            var anonymous = HTTP.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(anonymous.statusCode()).isEqualTo(401);
            String encoded = java.util.Base64.getEncoder().encodeToString(
                    ("prometheus:" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var scrape = HTTP.send(HttpRequest.newBuilder(uri).header("Authorization", "Basic " + encoded).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(scrape.statusCode()).isEqualTo(200);
            assertThat(scrape.body()).contains("hikaricp_connections_active", "hikaricp_connections_max");
            URI financial = uri.resolve("/api/v1/accounts");
            assertThat(HTTP.send(HttpRequest.newBuilder(financial).header("Authorization", "Basic " + encoded)
                    .GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        }
    }
    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String MIGRATION = UUID.randomUUID().toString();
    private static final String RUNTIME = UUID.randomUUID().toString();
    private static final PostgreSQLContainer DB = database();

    private static PostgreSQLContainer database() {
        return new PostgreSQLContainer("postgres:17")
                .withDatabaseName("ledger_test").withUsername("ledger_admin").withPassword(ADMIN)
                .withEnv("PGPASSWORD", ADMIN).withEnv("MIGRATION_PASSWORD", MIGRATION)
                .withEnv("RUNTIME_PASSWORD", RUNTIME)
                .withCopyFileToContainer(MountableFile.forHostPath("ops/provision.sql"), "/provision.sql");
    }

    private static void provision(PostgreSQLContainer database) throws Exception {
        var result = database.execInContainer("psql", "-X", "-U", database.getUsername(),
                "-d", database.getDatabaseName(), "-f", "/provision.sql");
        assertThat(result.getExitCode()).as("provision.sql").isZero();
    }
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() throws Exception {
        DB.start();
        provision(DB);
        DatabaseMigration.run(DB.getJdbcUrl(), MIGRATION);
        provision(DB);
        try (var migration = DriverManager.getConnection(DB.getJdbcUrl(), "ledger_migrator", MIGRATION);
             var sql = migration.createStatement()) {
            sql.execute("CREATE TABLE ledger.protected_probe (id integer PRIMARY KEY)");
            sql.execute("ALTER TABLE ledger.protected_probe ADD COLUMN note text");
            sql.execute("CREATE FUNCTION ledger.guard() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END'");
            sql.execute("CREATE TRIGGER integrity_guard BEFORE INSERT ON ledger.protected_probe "
                    + "FOR EACH ROW EXECUTE FUNCTION ledger.guard()");
        }
        app = boot();
    }

    private static ConfigurableApplicationContext boot() {
        return boot("--spring.profiles.active=test", "--server.port=0");
    }

    private static ConfigurableApplicationContext boot(String... args) {
        // Keep the production role and schema. Only the disposable URL and secret change.
        return new SpringApplicationBuilder(FinledgerApplication.class)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("isolated", Map.of(
                                "spring.datasource.url", DB.getJdbcUrl(),
                                "RUNTIME_PASSWORD", RUNTIME,
                                "spring.flyway.enabled", "false",
                                "finledger.version", "test-build"))))
                .run(args);
    }

    @AfterAll
    static void stop() {
        if (app != null) app.close();
        DB.stop();
    }

    private HttpResponse<String> request(String method, String path) throws Exception {
        String port = app.getEnvironment().getRequiredProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(12)).method(method, HttpRequest.BodyPublishers.noBody()).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertHealth(int status, String state) throws Exception {
        var response = request("GET", "/actuator/health");
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("{\"status\":\"" + state + "\"}"));
    }

    @Test
    void startsWithValidationOnlyAndIsolatedPostgres() throws Exception {
        assertThat(app.isActive()).isTrue();
        assertThat(app.getBean(EntityManagerFactory.class).getProperties())
                .containsEntry("hibernate.hbm2ddl.auto", "validate");
        try (var connection = app.getBean(DataSource.class).getConnection()) {
            assertThat(connection.getMetaData().getDatabaseMajorVersion()).isEqualTo(17);
            assertThat(connection.getMetaData().getURL()).isEqualTo(DB.getJdbcUrl());
            assertThat(connection.getCatalog()).isEqualTo("ledger_test");
        }
    }

    @Test
    void systemContract() throws Exception {
        var response = request("GET", "/api/v1/system/info");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
                {"name":"FinLedger","version":"test-build","status":"RUNNING","environment":"test"}
                """));
    }

    @Test
    void healthShowsOnlyStatus() throws Exception {
        assertHealth(200, "UP");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/private", "/actuator", "/actuator/env", "/actuator/configprops",
            "/actuator/heapdump", "/actuator/health/db"})
    void deniesOtherPaths(String path) throws Exception {
        assertThat(request("GET", path).statusCode()).isEqualTo(403);
    }

    @Test
    void publicPathsAreReadOnly() throws Exception {
        assertThat(request("POST", "/api/v1/system/info").statusCode()).isEqualTo(403);
        assertThat(request("HEAD", "/actuator/health").statusCode()).isEqualTo(403);
    }

    private Map<String, Object> migration(PostgreSQLContainer database) {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                database.getJdbcUrl(), "ledger_migrator", MIGRATION);
        return new JdbcTemplate(source).queryForMap(
                "select version, success, checksum, installed_on from ledger.flyway_schema_history where version = '1'");
    }

    @Test
    void secondStartupPreservesSuccessfulMigration() {
        var original = migration(DB);
        assertThat(original).containsEntry("success", true);
        DatabaseMigration.run(DB.getJdbcUrl(), MIGRATION);
        try (var second = boot()) {
            assertThat(second.isActive()).isTrue();
            assertThat(migration(DB)).isEqualTo(original);
        }
    }

    @Test
    void upgradesExistingHistoryWithoutReplayingV1(@TempDir Path legacy) throws Exception {
        try (var old = database()) {
            old.start();
            // The old deployment had only V1, without financial repeatable scripts.
            String v1 = "V1__initialize_infrastructure.sql";
            Files.copy(Path.of("src/main/resources/db/migration", v1), legacy.resolve(v1));
            Flyway.configure().locations("filesystem:" + legacy)
                    .dataSource(old.getJdbcUrl(), old.getUsername(), ADMIN).load().migrate();
            var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    old.getJdbcUrl(), old.getUsername(), ADMIN);
            var before = new JdbcTemplate(source).queryForMap(
                    "select version, success, checksum, installed_on from public.flyway_schema_history where version = '1'");
            assertThat(before).containsEntry("checksum", 1160129754);
            provision(old);
            DatabaseMigration.run(old.getJdbcUrl(), MIGRATION);
            assertThat(migration(old)).isEqualTo(before);
        }
    }

    @Test
    void runtimeHasNoOwnershipOrElevatedPrivileges() {
        assertThat(app.getBeansOfType(Flyway.class)).isEmpty();
        var jdbc = new JdbcTemplate(app.getBean(DataSource.class));
        assertThat(jdbc.queryForObject("""
                SELECT current_user = 'ledger_runtime' AND current_schema = 'ledger'
                  AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit)
                  AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid)
                  AND NOT EXISTS (SELECT FROM pg_namespace WHERE nspowner = r.oid)
                  AND NOT EXISTS (SELECT FROM pg_class WHERE relowner = r.oid)
                  AND NOT has_function_privilege('ledger.guard()', 'EXECUTE')
                  AND NOT has_database_privilege(current_database(), 'CREATE,TEMP')
                  AND NOT has_schema_privilege('ledger', 'CREATE')
                FROM pg_roles r WHERE rolname = current_user
                """, Boolean.class)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE SCHEMA unauthorized",
            "CREATE TEMP TABLE scratch(id int)",
            "CREATE TABLE public.scratch(id int)",
            "CREATE TABLE ledger.scratch(id int)",
            "ALTER SCHEMA ledger RENAME TO hijacked",
            "ALTER TABLE ledger.protected_probe ADD COLUMN unauthorized int",
            "ALTER TABLE ledger.protected_probe DISABLE TRIGGER integrity_guard",
            "SET session_replication_role = replica",
            "TRUNCATE ledger.protected_probe",
            "DROP TABLE ledger.protected_probe",
            "SET ROLE ledger_admin",
            "SET ROLE ledger_migrator",
            "SELECT * FROM ledger.flyway_schema_history",
            "UPDATE ledger.flyway_schema_history SET success=false",
            "DELETE FROM ledger.flyway_schema_history",
            "INSERT INTO ledger.flyway_schema_history DEFAULT VALUES",
            "TRUNCATE ledger.flyway_schema_history"
    })
    void postgresRejectsUnauthorizedOperation(String operation) throws Exception {
        try (var runtime = app.getBean(DataSource.class).getConnection();
             var sql = runtime.createStatement()) {
            runtime.setAutoCommit(false);
            try {
                var denied = assertThrows(SQLException.class, () -> sql.execute(operation));
                assertThat(denied.getSQLState()).isEqualTo("42501");
            } finally {
                runtime.rollback();
            }
        }
    }

    @Test
    void healthDetectsOutageAndRecoversWithoutRestart() throws Exception {
        String adminUrl = DB.getJdbcUrl().replace("/ledger_test", "/postgres");
        try (var admin = DriverManager.getConnection(adminUrl, DB.getUsername(), DB.getPassword());
             var sql = admin.createStatement()) {
            sql.execute("ALTER DATABASE ledger_test ALLOW_CONNECTIONS false");
            try {
                sql.execute("SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE datname='ledger_test'");
                assertHealth(503, "DOWN");
            } finally {
                sql.execute("ALTER DATABASE ledger_test ALLOW_CONNECTIONS true");
            }
        }
        assertHealth(200, "UP");
    }

    @Test
    void repeatedProvisioningPreservesApprovedRuntimeGrantsAndProtectsFlywayHistory() throws Exception {
        try (var isolated = database()) {
            isolated.start();
            provision(isolated);
            DatabaseMigration.run(isolated.getJdbcUrl(), MIGRATION);

            try (var migrator = DriverManager.getConnection(isolated.getJdbcUrl(), "ledger_migrator", MIGRATION);
                 var sql = migrator.createStatement()) {
                sql.execute("CREATE TABLE ledger.grant_probe (id integer PRIMARY KEY, amount numeric(19,2) NOT NULL, status text NOT NULL)");
                sql.execute("INSERT INTO ledger.grant_probe (id, amount, status) VALUES (1, 100.00, 'ACTIVE')");
                sql.execute("CREATE TABLE ledger.ungranted_probe (id integer PRIMARY KEY)");
                sql.execute("""
                        CREATE FUNCTION ledger.grant_probe_fn() RETURNS integer
                        LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, ledger, pg_temp
                        AS $$ SELECT count(*)::integer FROM ledger.grant_probe $$
                        """);
                sql.execute("GRANT SELECT ON ledger.grant_probe TO ledger_runtime");
                sql.execute("GRANT UPDATE (status) ON ledger.grant_probe TO ledger_runtime");
                sql.execute("GRANT EXECUTE ON FUNCTION ledger.grant_probe_fn() TO ledger_runtime");
            }

            // Re-run provisioning (simulating password rotation / existing-volume reprovision)
            provision(isolated);

            try (var runtime = DriverManager.getConnection(isolated.getJdbcUrl(), "ledger_runtime", RUNTIME);
                 var sql = runtime.createStatement()) {
                // Approved table, column, and function grants MUST survive repeated provisioning
                try (var rs = sql.executeQuery("SELECT amount, status FROM ledger.grant_probe WHERE id = 1")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBigDecimal("amount")).isEqualByComparingTo("100.00");
                    assertThat(rs.getString("status")).isEqualTo("ACTIVE");
                }
                assertThat(sql.executeUpdate("UPDATE ledger.grant_probe SET status = 'FROZEN' WHERE id = 1")).isEqualTo(1);
                try (var rs = sql.executeQuery("SELECT ledger.grant_probe_fn()")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isEqualTo(1);
                }

                // PUBLIC restrictions must remain enforced
                try (var rs = sql.executeQuery("""
                        SELECT NOT has_table_privilege('public', 'ledger.grant_probe', 'SELECT')
                           AND NOT has_function_privilege('public', 'ledger.grant_probe_fn()', 'EXECUTE')
                        """)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                }

                // Unapproved operations and Flyway history MUST remain denied (42501)
                for (String deniedOp : new String[]{
                        "UPDATE ledger.grant_probe SET amount = 999.00 WHERE id = 1",
                        "INSERT INTO ledger.grant_probe (id, amount, status) VALUES (2, 50.00, 'ACTIVE')",
                        "DELETE FROM ledger.grant_probe WHERE id = 1",
                        "TRUNCATE ledger.grant_probe",
                        "SELECT * FROM ledger.ungranted_probe",
                        "SELECT * FROM ledger.flyway_schema_history"
                }) {
                    runtime.setAutoCommit(false);
                    try {
                        var ex = assertThrows(SQLException.class, () -> sql.execute(deniedOp));
                        assertThat(ex.getSQLState()).as("Expected 42501 for: %s", deniedOp).isEqualTo("42501");
                    } finally {
                        runtime.rollback();
                    }
                }
            }
        }
    }

    @Test
    void migrationSupportsConfigurableUrlAndComposeFallback() {
        var before = migration(DB);
        DatabaseMigration.runFromEnvironment(Map.of(
                "MIGRATION_DB_URL", DB.getJdbcUrl(),
                "MIGRATION_PASSWORD", MIGRATION)::get);
        assertThat(migration(DB)).isEqualTo(before);
        assertThat(before).containsEntry("checksum", 1160129754);

        assertThat(DatabaseMigration.resolveUrl(Map.of("POSTGRES_DB", "finledger")::get))
                .isEqualTo("jdbc:postgresql://postgres:5432/finledger");
        assertThat(DatabaseMigration.resolveUrl(Map.of(
                "POSTGRES_DB", "finledger",
                "MIGRATION_DB_URL", "jdbc:postgresql://127.0.0.1:5433/finledger")::get))
                .isEqualTo("jdbc:postgresql://127.0.0.1:5433/finledger");
    }

    @Test
    void migrationValidationRejectsMissingOrInvalidConfigWithoutLeakingSecrets() {
        String sentinelSecret = "SuperSecretMigrationPwd99!";

        var missingUrl = assertThrows(IllegalStateException.class,
                () -> DatabaseMigration.runFromEnvironment(Map.of("MIGRATION_PASSWORD", sentinelSecret)::get));
        assertThat(missingUrl.getMessage()).doesNotContain(sentinelSecret);

        var missingPwd = assertThrows(IllegalStateException.class,
                () -> DatabaseMigration.runFromEnvironment(Map.of("MIGRATION_DB_URL", DB.getJdbcUrl())::get));
        assertThat(missingPwd.getMessage()).contains("MIGRATION_PASSWORD");

        var invalidUrl = assertThrows(IllegalArgumentException.class,
                () -> DatabaseMigration.runFromEnvironment(Map.of(
                        "MIGRATION_DB_URL", "http://invalid-host/db",
                        "MIGRATION_PASSWORD", sentinelSecret)::get));
        assertThat(invalidUrl.getMessage()).doesNotContain(sentinelSecret);
    }
}
