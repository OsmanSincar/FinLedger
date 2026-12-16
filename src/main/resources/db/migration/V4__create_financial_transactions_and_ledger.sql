CREATE TABLE ledger.financial_transactions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    reference_code varchar(64) NOT NULL UNIQUE,
    transaction_type varchar(32) NOT NULL CHECK (transaction_type IN
        ('TRANSFER','OPENING_FUNDING','SIMULATED_DEPOSIT','SIMULATED_WITHDRAWAL','REVERSAL')),
    status varchar(20) NOT NULL DEFAULT 'PENDING',
    currency_code char(3) NOT NULL REFERENCES ledger.currencies ON DELETE RESTRICT,
    amount numeric(19,2) NOT NULL CONSTRAINT chk_ft_amount_valid
        CHECK (amount NOT IN ('NaN','Infinity','-Infinity') AND amount > 0 AND amount <= 999999999999999.99),
    source_account_id uuid NOT NULL REFERENCES ledger.accounts ON DELETE RESTRICT,
    destination_account_id uuid NOT NULL REFERENCES ledger.accounts ON DELETE RESTRICT,
    description varchar(500),
    initiated_by_user_id uuid NOT NULL REFERENCES ledger.users ON DELETE RESTRICT,
    reversal_of_transaction_id uuid REFERENCES ledger.financial_transactions ON DELETE RESTRICT,
    failure_reason varchar(500),
    created_at timestamptz NOT NULL DEFAULT now(),
    posted_at timestamptz,
    reversed_at timestamptz,
    CHECK (source_account_id <> destination_account_id),
    CHECK ((transaction_type = 'REVERSAL') = (reversal_of_transaction_id IS NOT NULL)),
    CHECK (id <> reversal_of_transaction_id),
    CHECK (status IN ('PENDING','POSTED','FAILED','REVERSED')),
    CHECK ((status IN ('POSTED','REVERSED')) = (posted_at IS NOT NULL)),
    CHECK ((status = 'REVERSED') = (reversed_at IS NOT NULL)),
    CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL))
);
CREATE UNIQUE INDEX uq_ft_single_active_reversal ON ledger.financial_transactions(reversal_of_transaction_id)
    WHERE reversal_of_transaction_id IS NOT NULL AND status IN ('PENDING','POSTED');
CREATE INDEX idx_ft_initiator_created ON ledger.financial_transactions(initiated_by_user_id,created_at DESC);
CREATE INDEX idx_ft_status_created ON ledger.financial_transactions(status,created_at DESC);

CREATE TABLE ledger.ledger_entries (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    transaction_id uuid NOT NULL REFERENCES ledger.financial_transactions ON DELETE RESTRICT,
    account_id uuid NOT NULL REFERENCES ledger.accounts ON DELETE RESTRICT,
    direction varchar(6) NOT NULL CHECK (direction IN ('DEBIT','CREDIT')),
    amount numeric(19,2) NOT NULL CHECK (amount NOT IN ('NaN','Infinity','-Infinity')
        AND amount > 0 AND amount <= 999999999999999.99),
    currency_code char(3) NOT NULL REFERENCES ledger.currencies ON DELETE RESTRICT,
    balance_after numeric(19,2) NOT NULL CHECK (balance_after NOT IN ('NaN','Infinity','-Infinity')
        AND abs(balance_after) <= 999999999999999.99),
    entry_sequence smallint NOT NULL CHECK (entry_sequence >= 1),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (transaction_id,entry_sequence)
);
CREATE INDEX idx_le_account_created ON ledger.ledger_entries(account_id,created_at DESC,entry_sequence DESC);
CREATE INDEX idx_le_transaction_id ON ledger.ledger_entries(transaction_id);
