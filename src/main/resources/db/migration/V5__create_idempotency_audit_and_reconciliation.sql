CREATE TABLE ledger.idempotency_keys (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    scope_user_id uuid NOT NULL REFERENCES ledger.users ON DELETE RESTRICT,
    operation_type varchar(40) NOT NULL CHECK (operation_type IN
        ('TRANSFER','OPENING_FUNDING','SIMULATED_DEPOSIT','SIMULATED_WITHDRAWAL','REVERSAL')),
    idempotency_key varchar(128) NOT NULL CHECK (idempotency_key ~ '^[^[:space:]]+$'),
    request_hash char(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    status varchar(20) NOT NULL DEFAULT 'IN_PROGRESS',
    transaction_id uuid UNIQUE REFERENCES ledger.financial_transactions ON DELETE RESTRICT,
    response_status_code smallint,
    response_body jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_idempotency_scope UNIQUE(scope_user_id,operation_type,idempotency_key),
    CHECK ((status = 'IN_PROGRESS' AND transaction_id IS NULL AND response_status_code IS NULL AND response_body IS NULL)
        OR (transaction_id IS NOT NULL AND response_body IS NOT NULL AND response_status_code IS NOT NULL
            AND ((status = 'COMPLETED' AND response_status_code = 201) OR (status = 'FAILED' AND response_status_code = 422))))
);

CREATE TABLE ledger.audit_logs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_type varchar(64) NOT NULL,
    actor_user_id uuid REFERENCES ledger.users ON DELETE RESTRICT,
    actor_role varchar(20) CHECK (actor_role IN ('CUSTOMER','ADMIN','AUDITOR','SYSTEM')),
    entity_type varchar(40) NOT NULL,
    entity_id uuid,
    action varchar(32) NOT NULL,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('SUCCESS','DENIED','FAILURE')),
    correlation_id varchar(64),
    ip_address inet,
    metadata jsonb NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_entity ON ledger.audit_logs(entity_type,entity_id,created_at DESC);
CREATE INDEX idx_audit_actor_created ON ledger.audit_logs(actor_user_id,created_at DESC) WHERE actor_user_id IS NOT NULL;
CREATE INDEX idx_audit_correlation_id ON ledger.audit_logs(correlation_id) WHERE correlation_id IS NOT NULL;

CREATE TABLE ledger.reconciliation_runs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    started_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    status varchar(20) NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING','MATCHED','MISMATCH_DETECTED','ERROR')),
    accounts_checked integer NOT NULL DEFAULT 0 CHECK (accounts_checked >= 0),
    discrepancies_found integer NOT NULL DEFAULT 0 CHECK (discrepancies_found >= 0),
    discrepancy_details jsonb,
    triggered_by varchar(64) NOT NULL
);
CREATE INDEX idx_recon_started_at ON ledger.reconciliation_runs(started_at DESC);
