package com.finledger;

import java.util.function.Function;

import org.flywaydb.core.Flyway;

final class DatabaseMigration {
    private static final String JDBC_POSTGRESQL_PREFIX = "jdbc:postgresql://";

    private DatabaseMigration() {}

    static void runFromEnvironment(Function<String, String> env) {
        String url = resolveUrl(env);
        String password = env.apply("MIGRATION_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing required MIGRATION_PASSWORD environment variable.");
        }
        run(url, password);
    }

    static String resolveUrl(Function<String, String> env) {
        String configuredUrl = env.apply("MIGRATION_DB_URL");
        if (configuredUrl != null && !configuredUrl.isBlank()) {
            return validateJdbcUrl(configuredUrl.trim());
        }
        String database = env.apply("POSTGRES_DB");
        if (database != null && !database.isBlank()) {
            return validateJdbcUrl(JDBC_POSTGRESQL_PREFIX + "postgres:5432/" + database.trim());
        }
        throw new IllegalStateException(
                "Missing migration database configuration: set MIGRATION_DB_URL or POSTGRES_DB.");
    }

    static void run(String url, String password) {
        String validUrl = validateJdbcUrl(url);
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Migration password must be non-blank.");
        }
        Flyway.configure()
                .dataSource(validUrl, "ledger_migrator", password)
                .defaultSchema("ledger")
                .schemas("ledger")
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private static String validateJdbcUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Migration JDBC URL must be non-blank.");
        }
        if (!url.startsWith(JDBC_POSTGRESQL_PREFIX) || url.length() <= JDBC_POSTGRESQL_PREFIX.length()) {
            throw new IllegalArgumentException(
                    "Invalid MIGRATION_DB_URL: must start with jdbc:postgresql://");
        }
        return url;
    }
}
