package com.finledger.financial;

import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;

import com.finledger.observability.RequestCorrelation;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class FinancialWork {
    private static final Logger LOG = LoggerFactory.getLogger(FinancialWork.class);
    private final JdbcTemplate jdbc;
    private final FinancialAccess access;
    private final FinancialAudit audit;
    private final MeterRegistry metrics;
    private final TransactionTemplate attempt;

    FinancialWork(JdbcTemplate jdbc, FinancialAccess access, FinancialAudit audit, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.metrics = metrics;
        this.attempt = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        attempt.setIsolationLevelName("ISOLATION_READ_COMMITTED");
    }

    <T> T run(BiFunction<UUID, String, T> work) {
        return run(RequestCorrelation.currentOrNew(), work);
    }

    <T> T run(String trace, BiFunction<UUID, String, T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Financial operations require a top-level boundary");
        }
        UUID actor = access.current();
        for (int number = 1; ; number++) {
            try {
                return attempt.execute(status -> {
                    jdbc.execute("set local lock_timeout = '3000ms'");
                    jdbc.execute("set local statement_timeout = '10000ms'");
                    return work.apply(actor, trace);
                });
            } catch (RuntimeException failure) {
                // TransactionTemplate has already released the connection.
                String state = sqlState(failure);
                if (number < 3 && ("40P01".equals(state) || "55P03".equals(state))) {
                    metrics.counter("financial.retry", "state", state).increment();
                    RequestCorrelation.correlate(LOG.atInfo(), trace).addKeyValue("sqlState", state)
                            .addKeyValue("attempt", number).log("financial_retry");
                    try {
                        Thread.sleep((number == 1 ? 50 : 150) + ThreadLocalRandom.current().nextInt(50));
                        continue;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (failure instanceof AccessDeniedException || "42501".equals(state)) {
                    audit.afterRollback(actor, "UNAUTHORIZED_ACCESS", "DENIED", trace);
                    throw FinancialAccess.denied();
                }
                if ("FL409".equals(state) || "FL410".equals(state)) {
                    audit.afterRollback(actor, "FL409".equals(state) ? "IDEMPOTENCY_CONFLICT" : "ALREADY_REVERSED",
                            "DENIED", trace);
                } else {
                    audit.afterRollback(actor, "REQUEST_FAILURE", "FAILURE", trace);
                }
                throw failure;
            }
        }
    }

    Timer.Sample startMeasurement() {
        return Timer.start(metrics);
    }

    void recordPosting(Timer.Sample sample, String operation, String outcome, boolean replay, String trace) {
        metrics.counter("financial.operations", "operation", operation, "outcome", outcome).increment();
        sample.stop(metrics.timer("financial.transaction.duration", "operation", operation, "outcome", outcome));
        if (replay || outcome.equals("idempotency_conflict")) {
            metrics.counter("financial.idempotency", "outcome", replay ? "replay" : "conflict").increment();
        }
        RequestCorrelation.correlate(LOG.atInfo(), trace).addKeyValue("operation", operation)
                .addKeyValue("outcome", outcome).addKeyValue("replayed", replay).log("financial_operation");
    }

    void recordReconciliation(int discrepancies, String trace) {
        metrics.counter("financial.reconciliation.runs", "outcome", discrepancies == 0 ? "matched" : "mismatch").increment();
        metrics.counter("financial.reconciliation.discrepancies").increment(discrepancies);
        RequestCorrelation.correlate(LOG.atInfo(), trace).addKeyValue("mismatch", discrepancies > 0)
                .log("financial_reconciliation");
    }

    static String sqlState(Throwable error) {
        // A pool can evict a broken connection before Spring attempts rollback.
        // Preserve the original connection failure without retrying a failed rollback.
        if (error instanceof TransactionSystemException tx && tx.getApplicationException() != null) {
            String original = sqlState(tx.getApplicationException());
            if (original.startsWith("08")) return original;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) return sql.getSQLState();
        }
        return "";
    }
}
