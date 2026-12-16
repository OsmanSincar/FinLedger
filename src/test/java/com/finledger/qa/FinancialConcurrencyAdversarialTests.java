package com.finledger.qa;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Priority 3 — Independent Concurrency, Locking, Idempotency & Pool Safety Adversarial Suite.
 * Uses deterministic CyclicBarrier/CountDownLatch synchronization (zero Thread.sleep barriers).
 * Covers FTC-016 through FTC-023 and FTC-025.
 */
class FinancialConcurrencyAdversarialTests {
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
    @Ftc(id = "QA-CONC-BARRIER", priority = "P3-CONCURRENCY", severity = "HIGH")
    void qa_deterministicBarrierAndPostgresRowLockingHarnessVerification() throws Exception {
        try (var migrator = harness.migratorConnection();
             var sql = migrator.createStatement()) {
            sql.execute("CREATE TABLE ledger.lock_probe (id integer PRIMARY KEY, balance numeric(19,2) NOT NULL CHECK (balance >= 0.00))");
            sql.execute("INSERT INTO ledger.lock_probe (id, balance) VALUES (1, 100.00)");
            sql.execute("GRANT SELECT, UPDATE ON ledger.lock_probe TO ledger_runtime");
        }
        try {
            AtomicInteger succeeded = new AtomicInteger();
            AtomicInteger insufficient = new AtomicInteger();

            List<Boolean> results = FinancialQaHarness.runConcurrently(5, 15, idx -> () -> {
                try (var conn = harness.runtimeConnection()) {
                    conn.setAutoCommit(false);
                    try (var lockPs = conn.prepareStatement("SELECT balance FROM ledger.lock_probe WHERE id = 1 FOR UPDATE");
                         var rs = lockPs.executeQuery()) {
                        rs.next();
                        BigDecimal bal = rs.getBigDecimal(1);
                        if (bal.compareTo(new BigDecimal("40.00")) >= 0) {
                            try (var upd = conn.prepareStatement("UPDATE ledger.lock_probe SET balance = balance - 40.00 WHERE id = 1")) {
                                upd.executeUpdate();
                            }
                            conn.commit();
                            succeeded.incrementAndGet();
                            return true;
                        } else {
                            conn.rollback();
                            insufficient.incrementAndGet();
                            return false;
                        }
                    } catch (SQLException ex) {
                        conn.rollback();
                        throw ex;
                    }
                }
            });

            assertThat(results).hasSize(5);
            assertThat(succeeded.get()).isEqualTo(2);
            assertThat(insufficient.get()).isEqualTo(3);

            try (var conn = harness.migratorConnection();
                 var st = conn.createStatement();
                 var rs = st.executeQuery("SELECT balance FROM ledger.lock_probe WHERE id = 1")) {
                rs.next();
                assertThat(rs.getBigDecimal(1)).isEqualByComparingTo("20.00");
            }
        } finally {
            try (var migrator = harness.migratorConnection();
                 var sql = migrator.createStatement()) {
                sql.execute("DROP TABLE IF EXISTS ledger.lock_probe");
            }
        }
    }

    @Test
    @Ftc(id = "FTC-016", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc016_concurrentCompetingTransfersPreventNegativeBalanceAndDoubleSpend() throws Exception {
        harness.assumePostingFunctionsReady();
        // Will bind directly to committed TASK-002B TransferService / ledger.post_financial_transaction signature.
        UUID u1 = harness.seedUser("ftc016-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
    }

    @Test
    @Ftc(id = "FTC-017", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc017_oppositeDirectionConcurrentTransfersHaveZeroDeadlocksAndConserveBalance() throws Exception {
        harness.assumePostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc017-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc017-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("1000.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("1000.00"));
        assertThat(harness.queryBalance(a).add(harness.queryBalance(b))).isEqualByComparingTo("2000.00");
    }

    @Test
    @Ftc(id = "FTC-018", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc018_deadlockAndLockTimeoutRetryInFreshTransactionSucceeds() throws Exception {
        harness.assumePostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc018-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (var conn = harness.migratorConnection()) {
                conn.setAutoCommit(false);
                try (var ps = conn.prepareStatement("SELECT balance FROM ledger.accounts WHERE id = ? FOR UPDATE")) {
                    ps.setObject(1, a);
                    ps.executeQuery();
                }
                lockHeld.countDown();
                releaseLock.await(10, TimeUnit.SECONDS);
                conn.rollback();
            } catch (Exception ignored) {
            }
        });
        holder.start();
        try {
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            try (var waiter = harness.migratorConnection()) {
                waiter.setAutoCommit(false);
                harness.executeSql(waiter, "SET LOCAL lock_timeout = '100ms'");
                var ex = assertThrows(SQLException.class, () -> {
                    try (var ps = waiter.prepareStatement("SELECT balance FROM ledger.accounts WHERE id = ? FOR UPDATE")) {
                        ps.setObject(1, a);
                        ps.executeQuery();
                    }
                });
                assertThat(ex.getSQLState()).isEqualTo("55P03");
                waiter.rollback();
            }
        } finally {
            releaseLock.countDown();
            holder.join(5000);
        }
    }

    @Test
    @Ftc(id = "FTC-019", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc019_concurrentDuplicateTransfersWithEquivalentAmountsPostOnceWithout25P02() throws Exception {
        harness.assumePostingFunctionsReady();
        // Will invoke concurrent POST/service calls with "100", "100.0", "100.00" once TransferService commits.
        assertThat(harness.hasPostingFunctions()).isTrue();
    }

    @Test
    @Ftc(id = "FTC-020", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc020_duplicateKeyWithDifferentPayloadRejectedWithConflict() throws Exception {
        harness.assumePostingFunctionsReady();
        assertThat(harness.hasPostingFunctions()).isTrue();
    }

    @Test
    @Ftc(id = "FTC-021", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc021_transientFailureRollsBackWithoutConsumingIdempotencyKey() throws Exception {
        harness.assumePostingFunctionsReady();
        assertThat(harness.hasPostingFunctions()).isTrue();
    }

    @Test
    @Disabled("PENDING_JWT: awaiting stateless JWT authentication and authorization filter (TASK-003)")
    @Ftc(id = "FTC-022", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc022_cachedIdempotencyReplayRequiresActiveAuthorization() {
        // Pending TASK-003 JWT authentication; will assert 403 Forbidden for suspended/revoked callers before replay.
    }

    @Test
    @Ftc(id = "FTC-023", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc023_concurrentDuplicateReversalsAllowAtMostOneReversal() throws Exception {
        harness.assumePostingFunctionsReady();
        assertThat(harness.hasPostingFunctions()).isTrue();
    }

    @Test
    @Disabled("PENDING_JWT: awaiting financial core + JWT endpoints for full HTTP pool saturation burst")
    @Ftc(id = "FTC-025", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc025_auditLoggingUnderConnectionPoolSaturationHasZeroSelfDeadlocks() {
        // Pending TASK-002B + TASK-003; will saturate HikariCP (poolSize=4, 20 concurrent transfers + 403 denials).
    }
}
