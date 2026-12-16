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
 * Covers FTC-001 through FTC-008, runtime identity protection, exact allowlist, and drift remediation.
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

            sql.execute("GRANT CREATE ON SCHEMA ledger TO ledger_runtime");
            try (var rs = sql.executeQuery("SELECT has_schema_privilege('ledger_runtime', 'ledger', 'CREATE')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean(1)).isFalse();
            }
        }
    }

    @Test
    @Ftc(id = "QA-SEC-DRIFT", priority = "P2-SECURITY", severity = "HIGH")
    void qa_exactRuntimeAllowlistAndDriftRemediationViaFlywayMigration() throws Exception {
        harness.assertFinancialSchemaReady();

        // Exact allowlist verification on clean migrated DB
        assertThat(harness.findUnexpectedRuntimeTableGrants(FinancialQaHarness.APPROVED_RUNTIME_TABLE_GRANTS))
                .isEmpty();

        // Introduce manual privilege drift on an existing table and a probe table
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            sql.execute("GRANT DELETE ON ledger.audit_logs TO ledger_runtime");
            sql.execute("CREATE TABLE ledger.drift_probe (id integer PRIMARY KEY)");
            sql.execute("GRANT SELECT ON ledger.drift_probe TO ledger_runtime");
        }
        try {
            Set<String> unexpected = harness.findUnexpectedRuntimeTableGrants(
                    FinancialQaHarness.APPROVED_RUNTIME_TABLE_GRANTS);
            assertThat(unexpected).contains("audit_logs:DELETE", "drift_probe:SELECT");

            // Re-running Flyway migration must remediate drift even without editing R__grant_ledger_runtime_privileges.sql
            harness.migrate();
            assertThat(harness.findUnexpectedRuntimeTableGrants(FinancialQaHarness.APPROVED_RUNTIME_TABLE_GRANTS))
                    .isEmpty();
        } finally {
            try (var migrator = harness.migratorConnection();
                 var sql = migrator.createStatement()) {
                sql.execute("DROP TABLE IF EXISTS ledger.drift_probe");
            }
        }
    }

    @Test
    @Ftc(id = "QA-SEC-IDENTITY", priority = "P2-SECURITY", severity = "CRITICAL")
    void qa_runtimeCannotMintAdminOrAuditorOrEscalateExistingUserRole() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID customerId = harness.seedUser("sec-cust-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");

        try (var runtime = harness.runtimeConnection();
             var sql = runtime.createStatement()) {
            for (String op : new String[]{
                    "INSERT INTO ledger.users (email, full_name, password_hash, role, status) "
                            + "VALUES ('rogue-admin-" + UUID.randomUUID() + "@qa.local', 'Rogue', 'hash', 'ADMIN', 'ACTIVE')",
                    "INSERT INTO ledger.users (email, full_name, password_hash, role, status) "
                            + "VALUES ('rogue-aud-" + UUID.randomUUID() + "@qa.local', 'Rogue', 'hash', 'AUDITOR', 'ACTIVE')",
                    "UPDATE ledger.users SET role = 'ADMIN' WHERE id = '" + customerId + "'",
                    "UPDATE ledger.users SET status = 'SUSPENDED' WHERE id = '" + customerId + "'",
                    "UPDATE ledger.users SET password_hash = 'hijacked' WHERE id = '" + customerId + "'"
            }) {
                runtime.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class, () -> sql.execute(op));
                    assertThat(ex.getSQLState()).as("Expected 42501 for: %s", op).isEqualTo("42501");
                } finally {
                    runtime.rollback();
                }
            }
        }
    }

    @Test
    @Ftc(id = "FTC-001", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc001_securityDefinerSearchPathPgTempOrderingAndPublicRevocation() throws Exception {
        harness.assertPostingFunctionsReady();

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
                            assertThat(entry).endsWith("pg_temp");
                        });
            }
            assertThat(inspected).isEqualTo(2);
        }

        // Private helper apply_posting must NOT be executable by ledger_runtime or PUBLIC
        try (var conn = harness.migratorConnection();
             var ps = conn.prepareStatement("""
                     SELECT has_function_privilege('public', p.oid, 'EXECUTE'),
                            has_function_privilege('ledger_runtime', p.oid, 'EXECUTE')
                     FROM pg_proc p
                     JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'ledger' AND p.proname = 'apply_posting'
                     """);
             var rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean(1)).isFalse();
            assertThat(rs.getBoolean(2)).isFalse();
        }
    }

    @Test
    @Ftc(id = "FTC-002", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc002_immutableTablesRejectUpdateDeleteTruncateUnderRuntimeAndMigrator() throws Exception {
        harness.assertFinancialSchemaReady();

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

        // Owner/migrator defense-in-depth: TRUNCATE CASCADE bypasses FK check to reach BEFORE TRUNCATE trigger (23001)
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            for (String op : new String[]{
                    "TRUNCATE ledger.ledger_entries CASCADE",
                    "TRUNCATE ledger.audit_logs CASCADE",
                    "TRUNCATE ledger.financial_transactions CASCADE"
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
        harness.assertFinancialSchemaReady();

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
        harness.assertFinancialSchemaReady();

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
        harness.assertFinancialSchemaReady();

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
            assertThat(sql.executeUpdate("UPDATE ledger.accounts SET status = 'FROZEN', version = version + 1 WHERE id = '" + acct + "'"))
                    .isEqualTo(1);
        }
    }

    @Test
    @Ftc(id = "FTC-006", priority = "P2-SECURITY", severity = "CRITICAL")
    void ftc006_runtimeCannotModifyOrDeleteCommittedIdempotencyKeys() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc006-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc006-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);
        String key = "K-LOCKED-" + UUID.randomUUID();

        // Create a real COMPLETED idempotency key linked to a real POSTED transaction
        String res = harness.postFinancialTransaction(u1, key, "TRANSFER", a, b, "USD", new BigDecimal("10.00"), "lock");
        assertThat(res).contains("\"status\": 201");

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
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc008-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc008-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("100.00"));
        UUID cEur = harness.seedCustomerAccount(u2, "EUR", new BigDecimal("100.00"));
        UUID reserveUsd = harness.systemReserveAccount("USD");

        // 1. Cross-user debit (U1 trying to debit U2's account B) -> 42501
        var crossUser = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-1", "TRANSFER", b, a, "USD", new BigDecimal("10.00"), ""));
        assertThat(crossUser.getSQLState()).isEqualTo("42501");

        // 2. Self-transfer -> 22023
        var selfTx = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-2", "TRANSFER", a, a, "USD", new BigDecimal("10.00"), ""));
        assertThat(selfTx.getSQLState()).isEqualTo("22023");

        // 3. Cross-currency transfer -> 22023
        var crossCcy = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-3", "TRANSFER", a, cEur, "USD", new BigDecimal("10.00"), ""));
        assertThat(crossCcy.getSQLState()).isEqualTo("22023");

        // 4. Customer attempting ADMIN operation (OPENING_FUNDING) -> 42501
        var custAdmin = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-4", "OPENING_FUNDING", reserveUsd, a, "USD", new BigDecimal("10.00"), ""));
        assertThat(custAdmin.getSQLState()).isEqualTo("42501");

        // 5. Negative amount & excess precision -> 22023
        var negAmt = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-5", "TRANSFER", a, b, "USD", new BigDecimal("-5.00"), ""));
        assertThat(negAmt.getSQLState()).isEqualTo("22023");

        var excessScale = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-6", "TRANSFER", a, b, "USD", new BigDecimal("10.126"), ""));
        assertThat(excessScale.getSQLState()).isEqualTo("22023");

        // 6. Suspended user cannot replay a previously completed idempotency key (DB-level FTC-022 check)
        String ok = harness.postFinancialTransaction(u1, "K-008-REPLAY", "TRANSFER", a, b, "USD", new BigDecimal("5.00"), "ok");
        assertThat(ok).contains("\"status\": 201");
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            sql.execute("UPDATE ledger.users SET status = 'SUSPENDED' WHERE id = '" + u1 + "'");
        }
        var suspendedReplay = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-008-REPLAY", "TRANSFER", a, b, "USD", new BigDecimal("5.00"), "ok"));
        assertThat(suspendedReplay.getSQLState()).isEqualTo("42501");

        assertThat(harness.queryBalance(a)).isEqualByComparingTo("95.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("105.00");
    }
}
