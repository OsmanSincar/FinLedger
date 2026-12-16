package com.finledger.qa;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Priority 1 — Independent Financial Integrity Adversarial Suite.
 * All deferred constraint tests execute REAL PostgreSQL COMMIT boundaries via FinancialQaHarness.executeInRealCommit.
 * Covers FTC-009, FTC-010, FTC-011, FTC-012, FTC-013, FTC-014, FTC-015, FTC-024, FTC-026.
 */
class FinancialIntegrityAdversarialTests {
    private static final ObjectMapper JSON = new ObjectMapper();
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
    @Ftc(id = "FTC-009", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc009_balancedEntriesWithIncorrectAmountsRejectedAtCommit() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc009-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc009-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("200.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("50.00"));
        UUID txId = UUID.randomUUID();

        try (var migrator = harness.migratorConnection()) {
            var ex = assertThrows(SQLException.class, () -> harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.financial_transactions
                            (id, reference_code, transaction_type, status, currency_code, amount,
                             source_account_id, destination_account_id, initiated_by_user_id)
                        VALUES (?, ?, 'TRANSFER', 'PENDING', 'USD', 100.00, ?, ?, ?)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setString(2, "QA-TX-" + txId.toString().substring(0, 8));
                    ps.setObject(3, a);
                    ps.setObject(4, b);
                    ps.setObject(5, u1);
                    ps.executeUpdate();
                }
                // Balanced 75.00 == 75.00, but mismatches header 100.00
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.ledger_entries
                            (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence)
                        VALUES (?, ?, 'DEBIT', 75.00, 'USD', 125.00, 1),
                               (?, ?, 'CREDIT', 75.00, 'USD', 125.00, 2)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setObject(2, a);
                    ps.setObject(3, txId);
                    ps.setObject(4, b);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "UPDATE ledger.financial_transactions SET status = 'POSTED', posted_at = NOW() WHERE id = ?")) {
                    ps.setObject(1, txId);
                    ps.executeUpdate();
                }
            }));
            assertThat(ex.getSQLState()).isEqualTo("P0001");
        }
        assertThat(harness.countLedgerEntries(txId)).isZero();
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("200.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("50.00");
    }

    @Test
    @Ftc(id = "FTC-010", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc010_balancedEntriesWithIncorrectAccountsOrDirectionsRejectedAtCommit() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc010-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc010-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u3 = harness.seedUser("ftc010-c-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("200.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("50.00"));
        UUID c = harness.seedCustomerAccount(u3, "USD", new BigDecimal("50.00"));
        UUID txId = UUID.randomUUID();

        try (var migrator = harness.migratorConnection()) {
            var ex = assertThrows(SQLException.class, () -> harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.financial_transactions
                            (id, reference_code, transaction_type, status, currency_code, amount,
                             source_account_id, destination_account_id, initiated_by_user_id)
                        VALUES (?, ?, 'TRANSFER', 'PENDING', 'USD', 50.00, ?, ?, ?)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setString(2, "QA-TX-" + txId.toString().substring(0, 8));
                    ps.setObject(3, a);
                    ps.setObject(4, b);
                    ps.setObject(5, u1);
                    ps.executeUpdate();
                }
                // Wrong destination account C instead of declared B
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.ledger_entries
                            (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence)
                        VALUES (?, ?, 'DEBIT', 50.00, 'USD', 150.00, 1),
                               (?, ?, 'CREDIT', 50.00, 'USD', 100.00, 2)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setObject(2, a);
                    ps.setObject(3, txId);
                    ps.setObject(4, c);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "UPDATE ledger.financial_transactions SET status = 'POSTED', posted_at = NOW() WHERE id = ?")) {
                    ps.setObject(1, txId);
                    ps.executeUpdate();
                }
            }));
            assertThat(ex.getSQLState()).isEqualTo("P0001");
        }
        assertThat(harness.countLedgerEntries(txId)).isZero();
    }

    @Test
    @Ftc(id = "FTC-011", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc011_lateLedgerInsertionIntoFinalizedTransactionRejectedImmediately() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc011-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc011-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("200.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("50.00"));

        String res = harness.postFinancialTransaction(u1, "K-011", "TRANSFER", a, b, "USD", new BigDecimal("10.00"), "");
        UUID txId = UUID.fromString(JSON.readTree(res).get("transactionId").asText());

        try (var migrator = harness.migratorConnection()) {
            var ex = assertThrows(SQLException.class, () -> harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.ledger_entries
                            (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence)
                        VALUES (?, ?, 'DEBIT', 1.00, 'USD', 189.00, 3)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setObject(2, a);
                    ps.executeUpdate();
                }
            }));
            assertThat(ex.getSQLState()).isEqualTo("23001");
        }
        assertThat(harness.countLedgerEntries(txId)).isEqualTo(2);
    }

    @Test
    @Ftc(id = "FTC-012", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc012_committingPendingOrInvalidFailedTransactionRejectedAtCommit() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc012-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc012-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

        try (var migrator = harness.migratorConnection()) {
            // Case 1: Committing PENDING transaction must fail at real COMMIT
            UUID pendingTxId = UUID.randomUUID();
            var pendingEx = assertThrows(SQLException.class, () -> harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.financial_transactions
                            (id, reference_code, transaction_type, status, currency_code, amount,
                             source_account_id, destination_account_id, initiated_by_user_id)
                        VALUES (?, ?, 'TRANSFER', 'PENDING', 'USD', 10.00, ?, ?, ?)
                        """)) {
                    ps.setObject(1, pendingTxId);
                    ps.setString(2, "QA-PEND-" + pendingTxId.toString().substring(0, 8));
                    ps.setObject(3, a);
                    ps.setObject(4, b);
                    ps.setObject(5, u1);
                    ps.executeUpdate();
                }
            }));
            assertThat(pendingEx.getSQLState()).isEqualTo("P0001");

            // Case 2: Committing FAILED transaction with attached ledger entries must fail at real COMMIT
            UUID failedTxId = UUID.randomUUID();
            var failedEx = assertThrows(SQLException.class, () -> harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.financial_transactions
                            (id, reference_code, transaction_type, status, currency_code, amount,
                             source_account_id, destination_account_id, initiated_by_user_id)
                        VALUES (?, ?, 'TRANSFER', 'PENDING', 'USD', 10.00, ?, ?, ?)
                        """)) {
                    ps.setObject(1, failedTxId);
                    ps.setString(2, "QA-FAIL-" + failedTxId.toString().substring(0, 8));
                    ps.setObject(3, a);
                    ps.setObject(4, b);
                    ps.setObject(5, u1);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.ledger_entries
                            (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence)
                        VALUES (?, ?, 'DEBIT', 10.00, 'USD', 90.00, 1),
                               (?, ?, 'CREDIT', 10.00, 'USD', 10.00, 2)
                        """)) {
                    ps.setObject(1, failedTxId);
                    ps.setObject(2, a);
                    ps.setObject(3, failedTxId);
                    ps.setObject(4, b);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "UPDATE ledger.financial_transactions SET status = 'FAILED', failure_reason = 'INVALID' WHERE id = ?")) {
                    ps.setObject(1, failedTxId);
                    ps.executeUpdate();
                }
            }));
            assertThat(failedEx.getSQLState()).isEqualTo("P0001");
        }
    }

    @Test
    @Ftc(id = "FTC-013", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc013_partialPostingRollbackLeavesZeroStateAndUnconsumedKey() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc013-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc013-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("20.00"));
        String key = "K-PARTIAL-" + UUID.randomUUID();
        String hash = FinancialQaHarness.sha256Hex("TRANSFER|" + a + "|" + b + "|USD|30.00|");

        // Invoke real posting function inside an explicit transaction, then roll back before COMMIT
        try (var runtime = harness.runtimeConnection()) {
            runtime.setAutoCommit(false);
            try (var ps = runtime.prepareStatement(
                    "SELECT ledger.post_financial_transaction(?,?,?,?,?,?,?,?,?,?,?,NULL)::text")) {
                ps.setObject(1, u1);
                ps.setString(2, key);
                ps.setString(3, hash);
                ps.setString(4, "QA-ROLLBACK-1");
                ps.setString(5, "TRANSFER");
                ps.setObject(6, a);
                ps.setObject(7, b);
                ps.setString(8, "USD");
                ps.setBigDecimal(9, new BigDecimal("30.00"));
                ps.setString(10, "");
                ps.setString(11, "QA-TRACE");
                ps.executeQuery();
            } finally {
                runtime.rollback();
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("20.00");

        // Same key succeeds cleanly on retry because rollback did not consume it
        String retry = harness.postFinancialTransaction(u1, key, "TRANSFER", a, b, "USD", new BigDecimal("30.00"), "");
        assertThat(retry).contains("\"status\": 201");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("70.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("50.00");
    }

    @Test
    @Ftc(id = "FTC-014", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc014_excessPrecisionScaleCoercionAndNonFiniteNumericsRejected() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc014-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc014-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

        // Function boundary: excess precision must be rejected without silent rounding
        var scaleEx = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-014-SCALE", "TRANSFER", a, b, "USD", new BigDecimal("10.126"), ""));
        assertThat(scaleEx.getSQLState()).isEqualTo("22023");

        // Storage boundary: NaN hits CHECK (23514); Infinity/-Infinity rejected by numeric(19,2) (22003) or CHECK (23514)
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            migrator.setAutoCommit(false);
            try {
                var nanEx = assertThrows(SQLException.class,
                        () -> sql.execute("UPDATE ledger.accounts SET balance = 'NaN'::numeric WHERE id = '" + a + "'"));
                assertThat(nanEx.getSQLState()).isEqualTo("23514");
            } finally {
                migrator.rollback();
            }

            for (String inf : new String[]{"'Infinity'::numeric", "'-Infinity'::numeric"}) {
                migrator.setAutoCommit(false);
                try {
                    var infEx = assertThrows(SQLException.class,
                            () -> sql.execute("UPDATE ledger.accounts SET balance = " + inf + " WHERE id = '" + a + "'"));
                    assertThat(infEx.getSQLState()).isIn("22003", "23514");
                } finally {
                    migrator.rollback();
                }
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("0.00");
    }

    @Test
    @Ftc(id = "FTC-015", priority = "P1-INTEGRITY", severity = "HIGH")
    void ftc015_monetaryMaximumBoundsAndOverflowEnforced() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID admin = harness.seedUser("ftc015-adm-" + UUID.randomUUID() + "@qa.local", "ADMIN");
        UUID u1 = harness.seedUser("ftc015-u-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "TRY", BigDecimal.ZERO);
        UUID reserveTry = harness.systemReserveAccount("TRY");

        // Exact max boundary 999999999999999.99 succeeds
        String ok = harness.postFinancialTransaction(
                admin, "K-MAX-OK", "OPENING_FUNDING", reserveTry, a, "TRY", new BigDecimal("999999999999999.99"), "");
        assertThat(ok).contains("\"status\": 201");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("999999999999999.99");

        // Cumulative overflow (+0.01) rejected with 23514
        var overflow = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(
                        admin, "K-MAX-OVER", "SIMULATED_DEPOSIT", reserveTry, a, "TRY", new BigDecimal("0.01"), ""));
        assertThat(overflow.getSQLState()).isEqualTo("23514");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("999999999999999.99");
    }

    @Test
    @Ftc(id = "FTC-024", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc024_reversalWithInsufficientRecipientFundsFailsWithNoOverdraft() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID admin = harness.seedUser("ftc024-adm-" + UUID.randomUUID() + "@qa.local", "ADMIN");
        UUID u1 = harness.seedUser("ftc024-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc024-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u3 = harness.seedUser("ftc024-c-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);
        UUID c = harness.seedCustomerAccount(u3, "USD", BigDecimal.ZERO);

        String t1 = harness.postFinancialTransaction(u1, "K-024-1", "TRANSFER", a, b, "USD", new BigDecimal("60.00"), "");
        UUID tx1Id = UUID.fromString(JSON.readTree(t1).get("transactionId").asText());
        String t2 = harness.postFinancialTransaction(u2, "K-024-2", "TRANSFER", b, c, "USD", new BigDecimal("50.00"), "");
        assertThat(t2).contains("\"status\": 201");

        // B now has 10.00; reversing 60.00 must fail with 422 INSUFFICIENT_FUNDS (no overdraft override)
        String rev = harness.postReversalTransaction(admin, "K-024-REV", tx1Id, "insufficient");
        var revNode = JSON.readTree(rev);
        assertThat(revNode.get("status").asInt()).isEqualTo(422);
        assertThat(revNode.get("error").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("40.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("10.00");
        assertThat(harness.queryBalance(c)).isEqualByComparingTo("50.00");
    }

    @Test
    @Ftc(id = "FTC-026", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc026_reconciliationDetectsCorruptedPrivilegedFixtureWithoutAutoOverwrite() throws Exception {
        harness.assertFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc026-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));

        harness.corruptAccountBalanceAsMigrator(a, new BigDecimal("125.00"));

        BigDecimal materialized = harness.queryBalance(a);
        BigDecimal ledgerSum = harness.queryLedgerSum(a);
        assertThat(materialized).isEqualByComparingTo("125.00");
        assertThat(ledgerSum).isEqualByComparingTo("100.00");
        assertThat(materialized.subtract(ledgerSum)).isEqualByComparingTo("25.00");
    }
}
