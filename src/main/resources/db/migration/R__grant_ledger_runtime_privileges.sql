-- Reassert the allowlist on each deployment, even after manual privilege drift.
-- ${flyway:timestamp}
REVOKE ALL ON ALL TABLES IN SCHEMA ledger FROM PUBLIC, ledger_runtime;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA ledger FROM PUBLIC, ledger_runtime;
REVOKE ALL ON ALL ROUTINES IN SCHEMA ledger FROM PUBLIC, ledger_runtime;

GRANT SELECT ON ledger.users, ledger.accounts, ledger.currencies, ledger.ledger_entries,
    ledger.financial_transactions, ledger.audit_logs, ledger.idempotency_keys, ledger.reconciliation_runs
    TO ledger_runtime;
GRANT INSERT, UPDATE ON ledger.users, ledger.reconciliation_runs TO ledger_runtime;
GRANT INSERT ON ledger.accounts, ledger.audit_logs, ledger.idempotency_keys TO ledger_runtime;
GRANT UPDATE (status,updated_at,version) ON ledger.accounts TO ledger_runtime;
GRANT EXECUTE ON FUNCTION ledger.post_financial_transaction, ledger.post_reversal_transaction TO ledger_runtime;
