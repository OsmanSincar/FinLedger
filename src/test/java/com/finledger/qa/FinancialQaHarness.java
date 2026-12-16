package com.finledger.qa;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Independent PostgreSQL 17 adversarial QA harness.
 * Uses isolated ephemeral containers and separate finledger (admin), ledger_migrator,
 * and ledger_runtime connections. Never modifies development databases or volumes.
 */
public final class FinancialQaHarness implements AutoCloseable {
    private static final String SCHEMA = "ledger";

    public static final Set<String> APPROVED_RUNTIME_TABLE_GRANTS = Set.of(
            "users:SELECT", "users:INSERT", "users:UPDATE",
            "accounts:SELECT", "accounts:INSERT",
            "currencies:SELECT",
            "ledger_entries:SELECT",
            "financial_transactions:SELECT",
            "audit_logs:SELECT", "audit_logs:INSERT",
            "idempotency_keys:SELECT", "idempotency_keys:INSERT",
            "reconciliation_runs:SELECT", "reconciliation_runs:INSERT", "reconciliation_runs:UPDATE"
    );

    private final String adminPassword = UUID.randomUUID().toString();
    private final String migratorPassword = UUID.randomUUID().toString();
    private final String runtimePassword = UUID.randomUUID().toString();
    private final PostgreSQLContainer container;

    public FinancialQaHarness() {
        this.container = new PostgreSQLContainer("postgres:17")
                .withDatabaseName("ledger_qa")
                .withUsername("finledger")
                .withPassword(adminPassword)
                .withEnv("PGPASSWORD", adminPassword)
                .withEnv("MIGRATION_PASSWORD", migratorPassword)
                .withEnv("RUNTIME_PASSWORD", runtimePassword)
                .withCopyFileToContainer(MountableFile.forHostPath("ops/provision.sql"), "/provision.sql");
    }

    public void startProvisionAndMigrate() throws Exception {
        container.start();
        provision();
        migrate();
    }

    public void provision() throws Exception {
        var result = container.execInContainer(
                "psql", "-X", "-U", container.getUsername(),
                "-d", container.getDatabaseName(), "-f", "/provision.sql");
        assertThat(result.getExitCode())
                .as("ops/provision.sql failed: %s", result.getStderr())
                .isZero();
    }

    public void migrate() {
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), "ledger_migrator", migratorPassword)
                .defaultSchema(SCHEMA)
                .schemas(SCHEMA)
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    public Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(), adminPassword);
    }

    public Connection migratorConnection() throws SQLException {
        return DriverManager.getConnection(container.getJdbcUrl(), "ledger_migrator", migratorPassword);
    }

    public Connection runtimeConnection() throws SQLException {
        return DriverManager.getConnection(container.getJdbcUrl(), "ledger_runtime", runtimePassword);
    }

    public String jdbcUrl() {
        return container.getJdbcUrl();
    }

    /**
     * Mandatory assertion replacing soft assumptions: all 8 financial tables must exist.
     */
    public void assertFinancialSchemaReady() throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT COUNT(*) FROM pg_class c
                     JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname = 'ledger'
                       AND c.relkind = 'r'
                       AND c.relname IN (
                           'currencies', 'users', 'accounts',
                           'financial_transactions', 'ledger_entries',
                           'idempotency_keys', 'audit_logs', 'reconciliation_runs'
                       )
                     """);
             var rs = ps.executeQuery()) {
            rs.next();
            assertThat(rs.getInt(1))
                    .as("All 8 financial tables must exist in schema 'ledger'")
                    .isEqualTo(8);
        }
    }

    /**
     * Mandatory assertion replacing soft assumptions: both SECURITY DEFINER posting functions must exist.
     */
    public void assertPostingFunctionsReady() throws SQLException {
        assertFinancialSchemaReady();
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT COUNT(DISTINCT p.proname) FROM pg_proc p
                     JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'ledger'
                       AND p.proname IN ('post_financial_transaction', 'post_reversal_transaction')
                     """);
             var rs = ps.executeQuery()) {
            rs.next();
            assertThat(rs.getInt(1))
                    .as("Both SECURITY DEFINER posting functions must exist in schema 'ledger'")
                    .isEqualTo(2);
        }
    }

    @FunctionalInterface
    public interface SqlWork {
        void execute(Connection conn) throws SQLException;
    }

    /**
     * Executes work inside a real JDBC transaction and invokes an actual PostgreSQL COMMIT.
     */
    public void executeInRealCommit(Connection conn, SqlWork work) throws SQLException {
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            work.execute(conn);
            conn.commit();
        } catch (SQLException ex) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
                // Connection may already be aborted
            }
            throw ex;
        } finally {
            try {
                conn.setAutoCommit(previousAutoCommit);
            } catch (SQLException ignored) {
                // Ignore on closed connection
            }
        }
    }

    /**
     * Runs N tasks simultaneously using CyclicBarrier (deterministic start) and CountDownLatch (completion).
     */
    public static <T> List<T> runConcurrently(int threads, int timeoutSeconds, IntFunction<Callable<T>> taskFactory)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier startBarrier = new CyclicBarrier(threads);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        List<Future<T>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    try {
                        startBarrier.await(timeoutSeconds, TimeUnit.SECONDS);
                        return taskFactory.apply(index).call();
                    } finally {
                        doneLatch.countDown();
                    }
                }));
            }
            boolean completed = doneLatch.await(timeoutSeconds, TimeUnit.SECONDS);
            assertThat(completed)
                    .as("Concurrent tasks did not finish within %ds (possible deadlock or starvation)", timeoutSeconds)
                    .isTrue();
            List<T> results = new ArrayList<>(threads);
            for (Future<T> future : futures) {
                results.add(future.get(timeoutSeconds, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    public Set<String> findUnexpectedRuntimeTableGrants(Set<String> approvedTableGrants) throws SQLException {
        Set<String> unexpected = new HashSet<>();
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT table_name, privilege_type
                     FROM information_schema.role_table_grants
                     WHERE grantee = 'ledger_runtime'
                       AND table_schema = 'ledger'
                     """);
             var rs = ps.executeQuery()) {
            while (rs.next()) {
                String grant = rs.getString("table_name") + ":" + rs.getString("privilege_type");
                if (!approvedTableGrants.contains(grant)) {
                    unexpected.add(grant);
                }
            }
        }
        return unexpected;
    }

    public static String sha256Hex(String canonical) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public UUID systemReserveAccount(String currency) throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement(
                     "SELECT id FROM ledger.accounts WHERE account_type = 'SYSTEM_RESERVE' AND currency_code = ?")) {
            ps.setString(1, currency);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).as("SYSTEM_RESERVE for %s must exist", currency).isTrue();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    public String postFinancialTransaction(
            UUID actor, String key, String operation, UUID sourceId, UUID destId,
            String currency, BigDecimal amount, String memo) throws SQLException {
        String normalizedMemo = memo == null ? "" : memo.strip();
        String canonicalAmount = amount.stripTrailingZeros().scale() <= 2
                ? amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString()
                : amount.toPlainString();
        String hash = sha256Hex(operation + "|" + sourceId + "|" + destId + "|" + currency
                + "|" + canonicalAmount + "|" + normalizedMemo);
        String ref = "QA-" + UUID.randomUUID();
        try (var runtime = runtimeConnection();
             var ps = runtime.prepareStatement(
                     "SELECT ledger.post_financial_transaction(?,?,?,?,?,?,?,?,?,?,?,NULL)::text")) {
            ps.setObject(1, actor);
            ps.setString(2, key);
            ps.setString(3, hash);
            ps.setString(4, ref);
            ps.setString(5, operation);
            ps.setObject(6, sourceId);
            ps.setObject(7, destId);
            ps.setString(8, currency);
            ps.setBigDecimal(9, amount);
            ps.setString(10, normalizedMemo);
            ps.setString(11, "QA-TRACE");
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    public String postReversalTransaction(UUID adminId, String key, UUID originalTxId, String memo) throws SQLException {
        String normalizedMemo = memo == null ? "" : memo.strip();
        String hash = sha256Hex("REVERSAL|" + originalTxId + "|" + normalizedMemo);
        String ref = "QA-REV-" + UUID.randomUUID();
        try (var runtime = runtimeConnection();
             var ps = runtime.prepareStatement(
                     "SELECT ledger.post_reversal_transaction(?,?,?,?,?,?,?,NULL)::text")) {
            ps.setObject(1, adminId);
            ps.setString(2, key);
            ps.setString(3, hash);
            ps.setString(4, ref);
            ps.setObject(5, originalTxId);
            ps.setString(6, normalizedMemo);
            ps.setString(7, "QA-TRACE");
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    public UUID seedUser(String email, String role) throws SQLException {
        UUID id = UUID.randomUUID();
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     INSERT INTO ledger.users (id, email, full_name, password_hash, role, status)
                     VALUES (?, ?, 'QA User', '$2a$10$placeholderhashforqafixtureonly000000000000000000000', ?, 'ACTIVE')
                     """)) {
            ps.setObject(1, id);
            ps.setString(2, email);
            ps.setString(3, role);
            ps.executeUpdate();
        }
        return id;
    }

    /**
     * Opens a customer account at 0.00 (conforming to guard_account opening invariant)
     * and funds it via OPENING_FUNDING when initialBalance > 0.
     */
    public UUID seedCustomerAccount(UUID userId, String currency, BigDecimal initialBalance) throws SQLException {
        UUID id = UUID.randomUUID();
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     INSERT INTO ledger.accounts
                         (id, account_number, user_id, account_category, account_type,
                          normal_balance, currency_code, balance, allow_negative_balance, status)
                     VALUES (?, ?, ?, 'LIABILITY', 'CUSTOMER_CHECKING', 'CREDIT', ?, 0.00, FALSE, 'ACTIVE')
                     """)) {
            ps.setObject(1, id);
            ps.setString(2, "QA-" + currency + "-" + id.toString().substring(0, 8));
            ps.setObject(3, userId);
            ps.setString(4, currency);
            ps.executeUpdate();
        }
        if (initialBalance.compareTo(BigDecimal.ZERO) > 0) {
            UUID admin = seedUser("admin-seed-" + UUID.randomUUID() + "@qa.local", "ADMIN");
            UUID reserve = systemReserveAccount(currency);
            String json = postFinancialTransaction(
                    admin, "SEED-" + id, "OPENING_FUNDING", reserve, id, currency, initialBalance, "qa-seed");
            assertThat(json).contains("\"status\": 201");
        }
        return id;
    }

    public BigDecimal queryBalance(UUID accountId) throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("SELECT balance FROM ledger.accounts WHERE id = ?")) {
            ps.setObject(1, accountId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).as("Account %s must exist", accountId).isTrue();
                return rs.getBigDecimal(1);
            }
        }
    }

    public BigDecimal queryLedgerSum(UUID accountId) throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT COALESCE(SUM(
                         CASE WHEN le.direction = a.normal_balance THEN le.amount ELSE -le.amount END
                     ), 0.00)
                     FROM ledger.accounts a
                     LEFT JOIN ledger.ledger_entries le ON le.account_id = a.id
                     WHERE a.id = ?
                     GROUP BY a.id
                     """)) {
            ps.setObject(1, accountId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).as("Account %s must exist", accountId).isTrue();
                return rs.getBigDecimal(1);
            }
        }
    }

    public int countLedgerEntries(UUID transactionId) throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("SELECT COUNT(*) FROM ledger.ledger_entries WHERE transaction_id = ?")) {
            ps.setObject(1, transactionId);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public void corruptAccountBalanceAsMigrator(UUID accountId, BigDecimal corruptedBalance) throws SQLException {
        try (var conn = migratorConnection();
             var ps = conn.prepareStatement("UPDATE ledger.accounts SET balance = ? WHERE id = ?")) {
            ps.setBigDecimal(1, corruptedBalance);
            ps.setObject(2, accountId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    public void executeSql(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        }
    }

    @Override
    public void close() {
        container.stop();
    }
}
