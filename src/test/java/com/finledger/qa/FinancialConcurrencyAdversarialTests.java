package com.finledger.qa;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Priority 3 — Independent Concurrency, Locking, Idempotency & Pool Safety Adversarial Suite.
 * Uses deterministic CyclicBarrier/CountDownLatch synchronization (zero Thread.sleep barriers).
 * Covers FTC-016 through FTC-023 and FTC-025.
 */
class FinancialConcurrencyAdversarialTests {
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
    @Ftc(id = "FTC-016", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc016_concurrentCompetingTransfersPreventNegativeBalanceAndDoubleSpend() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc016-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc016-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

        List<Integer> statuses = FinancialQaHarness.runConcurrently(5, 15, i -> () -> {
            String res = harness.postFinancialTransaction(
                    u1, "K-016-" + i, "TRANSFER", a, b, "USD", new BigDecimal("40.00"), "compete-" + i);
            return JSON.readTree(res).get("status").asInt();
        });

        assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(statuses.stream().filter(s -> s == 422).count()).isEqualTo(3);
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("20.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("80.00");
        assertThat(harness.queryLedgerSum(a)).isEqualByComparingTo("20.00");
        assertThat(harness.queryLedgerSum(b)).isEqualByComparingTo("80.00");
    }

    @Test
    @Ftc(id = "FTC-017", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc017_oppositeDirectionConcurrentTransfersHaveZeroDeadlocksAndConserveBalance() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc017-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc017-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("1000.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", new BigDecimal("1000.00"));

        List<Integer> statuses = FinancialQaHarness.runConcurrently(20, 20, i -> () -> {
            boolean aToB = (i % 2 == 0);
            String res = harness.postFinancialTransaction(
                    aToB ? u1 : u2,
                    "K-017-" + i,
                    "TRANSFER",
                    aToB ? a : b,
                    aToB ? b : a,
                    "USD",
                    new BigDecimal("10.00"),
                    "opp-" + i);
            return JSON.readTree(res).get("status").asInt();
        });

        assertThat(statuses).hasSize(20).containsOnly(201);
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("1000.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("1000.00");
        assertThat(harness.queryLedgerSum(a)).isEqualByComparingTo("1000.00");
        assertThat(harness.queryLedgerSum(b)).isEqualByComparingTo("1000.00");
    }

    @Test
    @Ftc(id = "FTC-018", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc018_deadlockAndLockTimeoutRetryInFreshTransactionSucceeds() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc018-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc018-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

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
            try (var runtime = harness.runtimeConnection()) {
                runtime.setAutoCommit(false);
                harness.executeSql(runtime, "SET LOCAL lock_timeout = '100ms'");
                String hash = FinancialQaHarness.sha256Hex("TRANSFER|" + a + "|" + b + "|USD|25.00|");
                var ex = assertThrows(SQLException.class, () -> {
                    try (var ps = runtime.prepareStatement(
                            "SELECT ledger.post_financial_transaction(?,?,?,?,?,?,?,?,?,?,?,NULL)::text")) {
                        ps.setObject(1, u1);
                        ps.setString(2, "K-018-RETRY");
                        ps.setString(3, hash);
                        ps.setString(4, "QA-018-1");
                        ps.setString(5, "TRANSFER");
                        ps.setObject(6, a);
                        ps.setObject(7, b);
                        ps.setString(8, "USD");
                        ps.setBigDecimal(9, new BigDecimal("25.00"));
                        ps.setString(10, "");
                        ps.setString(11, "QA-TRACE");
                        ps.executeQuery();
                    }
                });
                assertThat(ex.getSQLState()).isEqualTo("55P03");
                runtime.rollback();
            }
        } finally {
            releaseLock.countDown();
            holder.join(5000);
        }

        // Fresh transaction retry with same key succeeds with zero 25P02 error
        String retry = harness.postFinancialTransaction(u1, "K-018-RETRY", "TRANSFER", a, b, "USD", new BigDecimal("25.00"), "");
        assertThat(retry).contains("\"status\": 201");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("75.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("25.00");
    }

    @Test
    @Ftc(id = "FTC-019", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc019_concurrentDuplicateTransfersWithEquivalentAmountsPostOnceWithout25P02() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc019-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc019-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("500.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);
        BigDecimal[] equivalents = {new BigDecimal("100"), new BigDecimal("100.0"), new BigDecimal("100.00")};

        List<String> txIds = FinancialQaHarness.runConcurrently(3, 15, i -> () -> {
            String res = harness.postFinancialTransaction(
                    u1, "K-019-DUP", "TRANSFER", a, b, "USD", equivalents[i], "dup");
            var node = JSON.readTree(res);
            assertThat(node.get("status").asInt()).isEqualTo(201);
            return node.get("transactionId").asText();
        });

        assertThat(Set.copyOf(txIds)).hasSize(1);
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("400.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("100.00");
        assertThat(harness.countLedgerEntries(UUID.fromString(txIds.get(0)))).isEqualTo(2);
    }

    @Test
    @Ftc(id = "FTC-020", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc020_duplicateKeyWithDifferentPayloadRejectedWithConflict() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc020-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc020-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("500.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

        String ok = harness.postFinancialTransaction(u1, "K-020-CONF", "TRANSFER", a, b, "USD", new BigDecimal("50.00"), "");
        assertThat(ok).contains("\"status\": 201");

        var conflict = assertThrows(SQLException.class, () ->
                harness.postFinancialTransaction(u1, "K-020-CONF", "TRANSFER", a, b, "USD", new BigDecimal("75.00"), ""));
        assertThat(conflict.getSQLState()).isEqualTo("FL409");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("450.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("50.00");
    }

    @Test
    @Ftc(id = "FTC-021", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc021_transientFailureRollsBackWithoutConsumingIdempotencyKey() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID u1 = harness.seedUser("ftc021-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc021-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);
        String key = "K-021-TRANS";

        // Simulate abrupt connection close before commit
        try (var runtime = harness.runtimeConnection()) {
            runtime.setAutoCommit(false);
            String hash = FinancialQaHarness.sha256Hex("TRANSFER|" + a + "|" + b + "|USD|20.00|");
            try (var ps = runtime.prepareStatement(
                    "SELECT ledger.post_financial_transaction(?,?,?,?,?,?,?,?,?,?,?,NULL)::text")) {
                ps.setObject(1, u1);
                ps.setString(2, key);
                ps.setString(3, hash);
                ps.setString(4, "QA-021-DROP");
                ps.setString(5, "TRANSFER");
                ps.setObject(6, a);
                ps.setObject(7, b);
                ps.setString(8, "USD");
                ps.setBigDecimal(9, new BigDecimal("20.00"));
                ps.setString(10, "");
                ps.setString(11, "QA-TRACE");
                ps.executeQuery();
            }
            // Closing without commit forces PostgreSQL server-side rollback
        }
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");

        String ok = harness.postFinancialTransaction(u1, key, "TRANSFER", a, b, "USD", new BigDecimal("20.00"), "");
        assertThat(ok).contains("\"status\": 201");
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("80.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("20.00");
    }

    @Test
    @Disabled("PENDING_JWT: awaiting stateless JWT + HTTP financial endpoints integration (TASK-003B); DB-layer suspended-user replay denial is verified in FTC-008")
    @Ftc(id = "FTC-022", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc022_cachedIdempotencyReplayRequiresActiveAuthorization() {
        // Pending TASK-003B JWT + HTTP financial controller integration.
    }

    @Test
    @Ftc(id = "FTC-023", priority = "P3-CONCURRENCY", severity = "CRITICAL")
    void ftc023_concurrentDuplicateReversalsAllowAtMostOneReversal() throws Exception {
        harness.assertPostingFunctionsReady();

        UUID admin = harness.seedUser("ftc023-adm-" + UUID.randomUUID() + "@qa.local", "ADMIN");
        UUID u1 = harness.seedUser("ftc023-a-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID u2 = harness.seedUser("ftc023-b-" + UUID.randomUUID() + "@qa.local", "CUSTOMER");
        UUID a = harness.seedCustomerAccount(u1, "USD", new BigDecimal("100.00"));
        UUID b = harness.seedCustomerAccount(u2, "USD", BigDecimal.ZERO);

        String posted = harness.postFinancialTransaction(u1, "K-023-ORIG", "TRANSFER", a, b, "USD", new BigDecimal("60.00"), "");
        UUID origTxId = UUID.fromString(JSON.readTree(posted).get("transactionId").asText());

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger conflicted = new AtomicInteger();

        FinancialQaHarness.runConcurrently(2, 15, i -> () -> {
            try {
                String res = harness.postReversalTransaction(admin, "K-023-REV-" + i, origTxId, "dup-rev");
                assertThat(JSON.readTree(res).get("status").asInt()).isEqualTo(201);
                succeeded.incrementAndGet();
                return "OK";
            } catch (SQLException ex) {
                assertThat(ex.getSQLState()).isEqualTo("FL410");
                conflicted.incrementAndGet();
                return "CONFLICT";
            }
        });

        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(conflicted.get()).isEqualTo(1);
        assertThat(harness.queryBalance(a)).isEqualByComparingTo("100.00");
        assertThat(harness.queryBalance(b)).isEqualByComparingTo("0.00");
        assertThat(harness.queryLedgerSum(a)).isEqualByComparingTo("100.00");
        assertThat(harness.queryLedgerSum(b)).isEqualByComparingTo("0.00");
    }

    @Test
    @Disabled("PENDING_JWT: awaiting stateless JWT + HTTP financial endpoints for HTTP 403/201 pool saturation burst (TASK-003B); service-layer pool burst is verified in RecoveryTests")
    @Ftc(id = "FTC-025", priority = "P3-CONCURRENCY", severity = "HIGH")
    void ftc025_auditLoggingUnderConnectionPoolSaturationHasZeroSelfDeadlocks() {
        // Pending TASK-003B JWT + HTTP financial controller integration.
    }
}
