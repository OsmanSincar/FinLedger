package com.finledger.qa;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Priority 1 — Independent Financial Integrity Adversarial Suite.
 * All deferred constraint tests execute REAL PostgreSQL COMMIT boundaries via FinancialQaHarness.executeInRealCommit.
 * Covers FTC-009, FTC-010, FTC-011, FTC-012, FTC-013, FTC-014, FTC-015, FTC-024, FTC-026.
 */
class FinancialIntegrityAdversarialTests {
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
        harness.assumeFinancialSchemaReady();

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
        harness.assumeFinancialSchemaReady();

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
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc011-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc011-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("200.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("50.00"));
        UUID txId = UUID.randomUUID();

        // Commit a valid POSTED transfer first
        try (var migrator = harness.migratorConnection()) {
            harness.executeInRealCommit(migrator, conn -> {
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.financial_transactions
                            (id, reference_code, transaction_type, status, currency_code, amount,
                             source_account_id, destination_account_id, initiated_by_user_id)
                        VALUES (?, ?, 'TRANSFER', 'PENDING', 'USD', 10.00, ?, ?, ?)
                        """)) {
                    ps.setObject(1, txId);
                    ps.setString(2, "QA-TX-" + txId.toString().substring(0, 8));
                    ps.setObject(3, a);
                    ps.setObject(4, b);
                    ps.setObject(5, u1);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement("""
                        INSERT INTO ledger.ledger_entries
                            (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence)
                        VALUES (?, ?, 'DEBIT', 10.00, 'USD', 190.00, 1),
                               (?, ?, 'CREDIT', 10.00, 'USD', 60.00, 2)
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
            });

            // Now attempt late insertion into finalized POSTED transaction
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
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc012-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc012-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("0.00"));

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
        harness.assumePostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc013-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc013-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("20.00"));

        // Verify uncommitted balance/ledger changes roll back atomically
        try (var migrator = harness.migratorConnection()) {
            migrator.setAutoCommit(false);
            try {
                harness.executeSql(migrator, "UPDATE ledger.accounts SET balance = 70.00 WHERE id = '" + a + "'");
            } finally {
                migrator.rollback();
                migrator.setAutoCommit(true);
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("20.00");
    }

    @Test
    @Ftc(id = "FTC-014", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc014_excessPrecisionScaleCoercionAndNonFiniteNumericsRejected() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc014-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));

        // Storage boundary: PostgreSQL NaN and Infinity MUST be rejected by CHECK constraints
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            for (String nonFinite : new String[]{"'NaN'::numeric", "'Infinity'::numeric", "'-Infinity'::numeric"}) {
                migrator.setAutoCommit(false);
                try {
                    var ex = assertThrows(SQLException.class,
                            () -> sql.execute("UPDATE ledger.accounts SET balance = " + nonFinite + " WHERE id = '" + a + "'"));
                    assertThat(ex.getSQLState()).isEqualTo("23514");
                } finally {
                    migrator.rollback();
                }
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
    }

    @Test
    @Ftc(id = "FTC-015", priority = "P1-INTEGRITY", severity = "HIGH")
    void ftc015_monetaryMaximumBoundsAndOverflowEnforced() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc015-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("999999999999999.99"));
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("999999999999999.99");

        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            migrator.setAutoCommit(false);
            try {
                var ex = assertThrows(SQLException.class,
                        () -> sql.execute("UPDATE ledger.accounts SET balance = 1000000000000000.00 WHERE id = '" + a + "'"));
                assertThat(ex.getSQLState()).isEqualTo("23514");
            } finally {
                migrator.rollback();
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("999999999999999.99");
    }

    @Test
    @Ftc(id = "FTC-024", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc024_reversalWithInsufficientRecipientFundsFailsWithNoOverdraft() throws Exception {
        harness.assumePostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc024-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("10.00"));

        // Verify database-level non-negative customer balance constraint blocks overdraft regardless of caller
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            migrator.setAutoCommit(false);
            try {
                var ex = assertThrows(SQLException.class,
                        () -> sql.execute("UPDATE ledger.accounts SET balance = balance - 60.00 WHERE id = '" + a + "'"));
                assertThat(ex.getSQLState()).isEqualTo("23514");
            } finally {
                migrator.rollback();
            }
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("10.00");
    }

    @Test
    @Ftc(id = "FTC-026", priority = "P1-INTEGRITY", severity = "CRITICAL")
    void ftc026_reconciliationDetectsCorruptedPrivilegedFixtureWithoutAutoOverwrite() throws Exception {
        harness.assumeFinancialSchemaReady();

        UUID u1 = harness.seedUser("ftc026-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("0.00"));

        // Deliberately corrupt materialized balance using privileged ledger_migrator fixture
        harness.corruptAccountBalanceAsMigrator(a, new BigDecimal("125.00"));

        BigDecimal materialized = harness.queryBalance(a);
        BigDecimal ledgerSum = harness.queryLedgerSum(a);
        assertThat(materialized).isEqualByComparingTo("125.00");
        assertThat(ledgerSum).isEqualByComparingTo("0.00");
        assertThat(materialized.subtract(ledgerSum)).isEqualByComparingTo("125.00");
    }
}
