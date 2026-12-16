package com.finledger.financial;

import com.finledger.observability.RequestCorrelation;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@EnableScheduling
public class ReconciliationService {
    public record Report(UUID id, String status, int checked, int discrepancies, String details) {}
    private static final String CHECK = """
            with totals as (
                select a.id, a.balance,
                    coalesce(sum(case when e.direction=a.normal_balance then e.amount else -e.amount end),0) as journal
                from ledger.accounts a left join ledger.ledger_entries e on e.account_id=a.id
                group by a.id
            ), differences as (
                select jsonb_build_object('accountId',id,'materializedBalance',balance,
                            'ledgerBalance',journal,'delta',balance-journal) as detail
                from totals where balance<>journal
                union all
                select jsonb_build_object('currency',currency_code,'trialDelta',
                    sum(case when direction='DEBIT' then amount else -amount end))
                from ledger.ledger_entries group by currency_code
                having sum(case when direction='DEBIT' then amount else -amount end)<>0
            )
            select (select count(*) from totals),count(*),coalesce(jsonb_agg(detail),'[]')::text from differences
            """;
    private final JdbcTemplate jdbc;
    private final FinancialAccess access;
    private final FinancialAudit audit;
    private final FinancialWork work;
    private final TransactionTemplate snapshot;
    private final TransactionTemplate write;

    ReconciliationService(JdbcTemplate jdbc, FinancialAccess access, FinancialAudit audit, FinancialWork work) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.work = work;
        var manager = new JdbcTransactionManager(jdbc.getDataSource());
        manager.setEnforceReadOnly(true);
        snapshot = new TransactionTemplate(manager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevelName("ISOLATION_REPEATABLE_READ");
        write = new TransactionTemplate(manager);
    }

    public Report run() {
        return reconcile(access.current());
    }

    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    private void scheduled() {
        reconcile(null);
    }

    private Report reconcile(UUID actor) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Reconciliation requires an independent snapshot");
        }
        UUID id = UUID.randomUUID();
        String trace = RequestCorrelation.currentOrNew();
        String role = actor == null ? "SYSTEM" : access.role(actor);
        if (role.equals("CUSTOMER")) {
            audit.afterRollback(actor, "UNAUTHORIZED_ACCESS", "DENIED", trace);
            throw new AccessDeniedException("Reconciliation denied");
        }
        OffsetDateTime started = OffsetDateTime.now(ZoneOffset.UTC);
        Report report = snapshot.execute(status -> jdbc.queryForObject(CHECK, (rs, row) ->
                new Report(id, rs.getInt(2) == 0 ? "MATCHED" : "MISMATCH_DETECTED",
                        rs.getInt(1), rs.getInt(2), rs.getString(3))));
        write.executeWithoutResult(status -> {
            jdbc.update("""
                    insert into ledger.reconciliation_runs(id,started_at,completed_at,status,accounts_checked,
                        discrepancies_found,discrepancy_details,triggered_by)
                    values (?,?,clock_timestamp(),?,?,?,?::jsonb,?)
                    """, id, started, report.status(), report.checked(), report.discrepancies(), report.details(),
                    actor == null ? "SCHEDULED_JOB" : role + ":" + actor);
            if (report.discrepancies() > 0) {
                audit.record(actor, "CRITICAL_RECONCILIATION_MISMATCH", "RECONCILIATION_RUN",
                        id, "RECONCILE", "FAILURE", trace);
            }
        });
        work.recordReconciliation(report.discrepancies(), trace);
        return report;
    }
}
