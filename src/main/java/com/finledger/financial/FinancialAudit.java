package com.finledger.financial;

import java.util.UUID;

import com.finledger.observability.RequestCorrelation;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class FinancialAudit {
    private final JdbcTemplate jdbc;
    private final MeterRegistry metrics;

    FinancialAudit(JdbcTemplate jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    void record(UUID actor, String event, String entity, UUID id, String action, String outcome, String trace) {
        jdbc.update("""
                insert into ledger.audit_logs(event_type,actor_user_id,actor_role,entity_type,entity_id,action,outcome,correlation_id)
                values (?, ?, (select role from ledger.users where id=?), ?, ?, ?, ?, ?)
                """, event, actor, actor, entity, id, action, outcome, trace);
    }

    void afterRollback(UUID actor, String event, String outcome, String trace) {
        try {
            record(actor, event, "REQUEST", null, "REQUEST", outcome, trace);
        } catch (RuntimeException unavailable) {
            RequestCorrelation.correlate(LoggerFactory.getLogger(FinancialAudit.class).atError(), trace)
                    .addKeyValue("event", event).log("CRITICAL_AUDIT_PERSISTENCE_FAILURE");
            metrics.counter("financial.audit.persistence.failures").increment();
        }
    }
}
