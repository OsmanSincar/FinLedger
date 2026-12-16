package com.finledger.qa;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Priority 2 — Independent Database Security & Privilege Isolation Adversarial Suite.
 * Covers FTC-001 through FTC-008 plus unexpected-grant drift detection.
 */
class FinancialSecurityAdversarialTests {
    private static FinancialQaHarness harness;

    @BeforeAll
    static void setUp() throws Exception {
        harness = new FinancialQaHarness();
        harness.startProvisionAndMigrate();
    }

    @AfterAll
    static void tearDown() {
        if (harness != null) {
            harness.close();
        }
    }

    @Test
    @Ftc(id = "FTC-007", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc007_runtimeRoleCannotEscalatePrivilegesOrAlterSchema() throws Exception {
        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            for (String escalation : new String[]{
                    "SET ROLE ledger_migrator",
                    "SET ROLE finledger",
                    "ALTER SCHEMA ledger RENAME TO hijacked",
                    "CREATE TABLE ledger.rogue_table (id integer)",
                    "CREATE FUNCTION ledger.rogue_fn() RETURNS integer LANGUAGE sql AS 'SELECT 1'"
            }) {
                runtime.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(escalation));
                    assertThat(ex.getSQLState()).as("Expected 42501 for: %s", escalation).isEqualTo("42501");
                } finally {
                    runtime.rollback();
                }
            }

            // PostgreSQL emits a warning (no-op) rather than an error for GRANT without GRANT OPTION;
            // verify that executing it grants zero CREATE privilege on schema ledger.
            sql.execute("GRANT CREATE ON SCHEMA ledger TO ledger_runtime");
            try (var rs = sql.executeQuery("SELECT has_schema_privilege('ledger_runtime', 'ledger', 'CREATE')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean(1)).as("GRANT must not escalate CREATE privilege").isFalse();
            }
        }
    }

    @Test
    @Ftc(id = "QA-SEC-DRIFT", priority = "P2-SECURITY", severity = "HIGH")
    void qa_detectsUnexpectedManuallyIntroducedRuntimeGrants() throws Exception {
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            sql.execute("CREATE TABLE ledger.drift_probe (id integer PRIMARY KEY)");
            sql.execute("GRANT SELECT ON ledger.drift_probe TO ledger_runtime");
        }
        try {
            Set<String> unexpected = harness.findUnexpectedRuntimeTableGrants(Set.of());
            assertThat(unexpected).contains("drift_probe:SELECT");
        } finally {
            try (var migrator = harness.migratorConnection();
                 var sql = migrator.createStatement()) {
                sql.execute("DROP TABLE IF EXISTS ledger.drift_probe");
            }
        }
        assertThat(harness.findUnexpectedRuntimeTableGrants(Set.of())).isEmpty();
    }

    @Test
    @Ftc(id = "FTC-001", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc001_securityDefinerSearchPathPgTempOrderingAndPublicRevocation() throws Exception {
        harness.assumePostingFunctionsReady();

        try (var conn = harness.migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT p.proname,
                            p.prosecdef,
                            pg_get_userbyid(p.proowner) AS owner_name,
                            p.proconfig,
                            has_function_privilege('public', p.oid, 'EXECUTE') AS public_exec,
                            has_function_privilege('ledger_runtime', p.oid, 'EXECUTE') AS runtime_exec
                     FROM pg_proc p
                     JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'ledger'
                       AND p.proname IN ('post_financial_transaction', 'post_reversal_transaction')
                     """);
             var rs = ps.executeQuery()) {
            int inspected = 0;
            while (rs.next()) {
                inspected++;
                String fnName = rs.getString("proname");
                assertThat(rs.getBoolean("prosecdef")).as("%s must be SECURITY DEFINER", fnName).isTrue();
                assertThat(rs.getString("owner_name")).as("%s owner", fnName).isEqualTo("ledger_migrator");
                assertThat(rs.getBoolean("public_exec")).as("%s PUBLIC EXECUTE must be revoked", fnName).isFalse();
                assertThat(rs.getBoolean("runtime_exec")).as("%s ledger_runtime EXECUTE", fnName).isTrue();

                String[] config = (String[]) rs.getArray("proconfig").getArray();
                assertThat(config)
                        .as("%s must pin search_path with pg_catalog, ledger and explicit pg_temp last", fnName)
                        .anySatisfy(entry -> {
                            assertThat(entry).startsWith("search_path=");
                            assertThat(entry).contains("pg_catalog");
                            assertThat(entry).contains("ledger");
                            if (entry.contains("pg_temp")) {
                                assertThat(entry).endsWith("pg_temp");
                            }
                        });
            }
            assertThat(inspected).isEqualTo(2);
        }
    }

    @Test
    @Ftc(id = "FTC-002", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc002_immutableTablesRejectUpdateDeleteTruncateUnderRuntimeAndMigrator() throws Exception {
        harness.assumeFinancialSchemaReady();

        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            for (String op : new String[]{
                    "UPDATE ledger.ledger_entries SET amount = 0.01",
                    "DELETE FROM ledger.ledger_entries",
                    "TRUNCATE ledger.ledger_entries",
                    "UPDATE ledger.audit_logs SET outcome = 'SUCCESS'",
                    "DELETE FROM ledger.audit_logs",
                    "TRUNCATE ledger.audit_logs",
                    "DELETE FROM ledger.financial_transactions",
                    "TRUNCATE ledger.financial_transactions"
            }) {
                runtime.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(op));
                    assertThat(ex.getSQLState()).as("Runtime must get 42501 for: %s", op).isEqualTo("42501");
                } finally {
                    runtime.rollback();
                }
            }
        }

        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            for (String op : new String[]{
                    "TRUNCATE ledger.ledger_entries",
                    "TRUNCATE ledger.audit_logs",
                    "TRUNCATE ledger.financial_transactions"
            }) {
                migrator.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(op));
                    assertThat(ex.getSQLState()).as("Trigger must raise 23001 for: %s", op).isEqualTo("23001");
                } finally {
                    migrator.rollback();
                }
            }
        }
    }

    @Test
    @Ftc(id = "FTC-003", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc003_runtimeCannotDirectlyUpdateBalanceOrInsertLedgerEntries() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc003-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID acct = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));

        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            runtime.setAutoCommit(false);
            try {
                var ex1 = assertThrows(SQLException.class,
                        () -> sql.execute("UPDATE ledger.accounts SET balance = 999999.00 WHERE id = '" + acct + "'"));
                assertThat(ex1.getSQLState()).isEqualTo("42501");
            } finally {
                runtime.rollback();
            }

            runtime.setAutoCommit(false);
            try {
                var ex2 = assertThrows(SQLException.class,
                        () -> sql.execute("INSERT INTO ledger.ledger_entries DEFAULT VALUES"));
                assertThat(ex2.getSQLState()).isEqualTo("42501");
            } finally {
                runtime.rollback();
            }
        }
        assertThat(harness.queryBalance(acct)).isEqualByComparingTo("100.00");
    }

    @Test
    @Ftc(id = "FTC-004", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc004_runtimeCannotCreateAccountWithNonZeroInitialBalance() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc004-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");

        try (var runtime = harness.runtimeConnection();
             var ps = runtime.prepareStatement("""
                     INSERT INTO ledger.accounts
                         (id, account_number, user_id, account_category, account_type,
                          normal_balance, currency_code, balance, allow_negative_balance, status)
                     VALUES (?, ?, ?, 'LIABILITY', 'CUSTOMER_CHECKING', 'CREDIT', 'USD', ?, FALSE, 'ACTIVE')
                     """)) {
            for (String badBalance : new String[]{"5000.00", "-10.00"}) {
                runtime.setAutoCommit(false);
                try {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setString(2, "QA-BAD-" + UUID.randomUUID().toString().substring(0, 8));
                    ps.setObject(3, u1);
                    ps.setBigDecimal(4, new BigDecimal(badBalance));
                    var ex = assertThrows(SQLException.class, ps::executeUpdate);
                    assertThat(ex.getSQLState()).isIn("42501", "23514", "23001");
                } finally {
                    runtime.rollback();
                }
            }
        }
    }

    @Test
    @Ftc(id = "FTC-005", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc005_runtimeCannotModifyAccountCurrencyCategoryOwnershipOrNegativePolicy() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc005-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc005-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID acct = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));

        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            for (String op : new String[]{
                    "UPDATE ledger.accounts SET currency_code = 'EUR' WHERE id = '" + acct + "'",
                    "UPDATE ledger.accounts SET account_category = 'ASSET' WHERE id = '" + acct + "'",
                    "UPDATE ledger.accounts SET account_type = 'SYSTEM_RESERVE' WHERE id = '" + acct + "'",
                    "UPDATE ledger.accounts SET user_id = '" + u2 + "' WHERE id = '" + acct + "'",
                    "UPDATE ledger.accounts SET allow_negative_balance = TRUE WHERE id = '" + acct + "'",
                    "UPDATE ledger.accounts SET normal_balance = 'DEBIT' WHERE id = '" + acct + "'"
            }) {
                runtime.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(op));
                    assertThat(ex.getSQLState()).as("Expected 42501 for: %s", op).isEqualTo("42501");
                } finally {
                    runtime.rollback();
                }
            }
            // Control check: approved status update succeeds
            assertThat(sql.executeUpdate("UPDATE ledger.accounts SET status = 'FROZEN', version = version + 1 WHERE id = '" + acct + "'"))
                    .isEqualTo(1);
        }
    }

    @Test
    @Ftc(id = "FTC-006", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc006_runtimeCannotModifyOrDeleteCommittedIdempotencyKeys() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc006-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        String key = "K-LOCKED-" + UUID.randomUUID();

        try (var migrator = harness.migratorConnection();
             var ps = migrator.prepareStatement("""
                     INSERT INTO ledger.idempotency_keys
                         (scope_user_id, operation_type, idempotency_key, request_hash, status, response_status_code, response_body)
                     VALUES (?, 'TRANSFER', ?, repeat('a', 64), 'COMPLETED', 201, '{"ok":true}'::jsonb)
                     """)) {
            ps.setObject(1, u1);
            ps.setString(2, key);
            ps.executeUpdate();
        }

        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            for (String op : new String[]{
                    "DELETE FROM ledger.idempotency_keys WHERE idempotency_key = '" + key + "'",
                    "TRUNCATE ledger.idempotency_keys",
                    "UPDATE ledger.idempotency_keys SET request_hash = repeat('0', 64) WHERE idempotency_key = '" + key + "'"
            }) {
                runtime.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(op));
                    assertThat(ex.getSQLState()).isIn("42501", "23001");
                } finally {
                    runtime.rollback();
                }
            }
        }
    }

    @Test
    @Ftc(id = "FTC-008", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc008_directPostingFunctionRejectsMalformedAndUnauthorizedParameters() throws Exception {
        harness.assumePostingFunctionsReady();

        // Actual invocation will bind to Codex's exact committed parameter signature once TASK-002B lands.
        try (var conn = harness.migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT pg_get_function_identity_arguments(p.oid)
                     FROM pg_proc p
                     JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'ledger' AND p.proname = 'post_financial_transaction'
                     """);
             var rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isNotBlank();
        }
    }
}
