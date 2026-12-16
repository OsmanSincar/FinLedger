# FinLedger — Database Architecture & Schema Design

> **Status:** Revised for Technical Lead Re-Review (TASK-002A-R1)  
> **Task:** TASK-002A-R1 — Financial Domain & Database Architecture Review Fixes  
> **Target Stack:** PostgreSQL 17 · Java 21 · Spring Boot (Modular Monolith)  
> **Scope:** Simulation-only core banking transaction engine (no real money, no external clearing rails)

---

## 1. Architectural Principles

FinLedger's persistence layer is designed around **double-entry accounting**, **least-privilege runtime execution**, and **defense-in-depth data integrity**:

1. **Immutable Ledger as Source of Truth:** Every monetary movement is recorded as a balanced set of append-only `ledger_entries` linked to a `financial_transactions` header. Ledger rows are never updated, deleted, or truncated, and no entries may be appended to finalized transactions.
2. **Controlled Atomic Posting for Materialized Balances:** Each account in `accounts` maintains a materialized `balance` updated atomically inside a controlled `SECURITY DEFINER` PostgreSQL posting function alongside its `ledger_entries`, transaction state, and idempotency result. The runtime application role cannot directly mutate `accounts.balance` or insert raw `ledger_entries`.
3. **Database-Enforced Financial Invariants:** Critical invariants—non-negative customer balances, positive finite 2-decimal amounts, immutable ledger/audit tables, transaction-type-specific double-entry rules, no committed `PENDING` transactions, and single-reversal protection—are enforced directly by PostgreSQL constraints, triggers, and privilege boundaries.
4. **Exact Fixed-Point Arithmetic (V1: TRY, USD, EUR):** All monetary columns use `NUMERIC(19, 2)` with explicit finite-value (`<> 'NaN'`, `<> 'Infinity'`, `<> '-Infinity'`) and upper-bound checks. Floating-point types (`REAL`, `DOUBLE PRECISION`, `FLOAT`) are strictly prohibited.
5. **UTC Timestamps Everywhere:** All temporal columns use `TIMESTAMPTZ` (stored in UTC).

---

## 2. Entity Relationship Diagram

```mermaid
erDiagram
    users ||--o{ accounts : "owns (customer accounts)"
    users ||--o{ financial_transactions : "initiates"
    users ||--o{ idempotency_keys : "scopes"
    users ||--o{ audit_logs : "acts_as"
    currencies ||--o{ accounts : "denominates"
    currencies ||--o{ financial_transactions : "denominates"
    currencies ||--o{ ledger_entries : "denominates"
    financial_transactions ||--|{ ledger_entries : "contains"
    accounts ||--o{ ledger_entries : "records"
    financial_transactions ||--o| financial_transactions : "reverses"
    financial_transactions ||--o| idempotency_keys : "deduplicated_by"

    users {
        uuid id PK
        varchar email UK
        varchar full_name
        varchar password_hash
        varchar role
        varchar status
        timestamptz created_at
        timestamptz updated_at
    }

    currencies {
        char3 code PK
        varchar name
        smallint minor_unit_scale
        boolean is_active
        timestamptz created_at
    }

    accounts {
        uuid id PK
        varchar account_number UK
        uuid user_id FK
        varchar account_category
        varchar account_type
        varchar normal_balance
        char3 currency_code FK
        numeric balance
        boolean allow_negative_balance
        varchar status
        bigint version
        timestamptz created_at
        timestamptz updated_at
    }

    financial_transactions {
        uuid id PK
        varchar reference_code UK
        varchar transaction_type
        varchar status
        char3 currency_code FK
        numeric amount
        uuid source_account_id FK
        uuid destination_account_id FK
        varchar description
        uuid initiated_by_user_id FK
        uuid reversal_of_transaction_id FK
        varchar failure_reason
        timestamptz created_at
        timestamptz posted_at
        timestamptz reversed_at
    }

    ledger_entries {
        uuid id PK
        uuid transaction_id FK
        uuid account_id FK
        varchar direction
        numeric amount
        char3 currency_code FK
        numeric balance_after
        smallint entry_sequence
        timestamptz created_at
    }

    idempotency_keys {
        uuid id PK
        uuid scope_user_id FK
        varchar operation_type
        varchar idempotency_key
        char64 request_hash
        varchar status
        uuid transaction_id FK
        smallint response_status_code
        jsonb response_body
        timestamptz created_at
        timestamptz updated_at
    }

    audit_logs {
        uuid id PK
        varchar event_type
        uuid actor_user_id FK
        varchar actor_role
        varchar entity_type
        uuid entity_id
        varchar action
        varchar outcome
        varchar correlation_id
        inet ip_address
        jsonb metadata
        timestamptz created_at
    }

    reconciliation_runs {
        uuid id PK
        timestamptz started_at
        timestamptz completed_at
        varchar status
        integer accounts_checked
        integer discrepancies_found
        jsonb discrepancy_details
        varchar triggered_by
    }
```

---

## 3. Complete Table Definitions

All primary keys use `UUID` (UUIDv7 recommended at the application layer for B-tree index locality, with `gen_random_uuid()` fallback in PostgreSQL 17). Text enums use `VARCHAR` with explicit `CHECK` constraints rather than PostgreSQL `ENUM` types so enum evolution remains non-blocking in migrations.

### 3.1 `users`

Stores authenticated principals (customers, administrators, and auditors).

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `email` | `VARCHAR(255)` | NOT NULL | — | `UNIQUE` (case-normalized via `LOWER(email)` unique index) |
| `full_name` | `VARCHAR(150)` | NOT NULL | — | `CHECK (LENGTH(TRIM(full_name)) > 0)` |
| `password_hash` | `VARCHAR(255)` | NOT NULL | — | Argon2id / BCrypt hash |
| `role` | `VARCHAR(20)` | NOT NULL | `'CUSTOMER'` | `CHECK (role IN ('CUSTOMER', 'ADMIN', 'AUDITOR'))` |
| `status` | `VARCHAR(20)` | NOT NULL | `'ACTIVE'` | `CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED'))` |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Creation timestamp (UTC) |
| `updated_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Updated on status/profile changes |

**Constraints:**
- `pk_users PRIMARY KEY (id)`
- `uq_users_email UNIQUE (email)`
- `chk_users_role CHECK (role IN ('CUSTOMER', 'ADMIN', 'AUDITOR'))`
- `chk_users_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED'))`
- `chk_users_full_name_non_empty CHECK (LENGTH(TRIM(full_name)) > 0)`

---

### 3.2 `currencies`

Reference table defining V1 supported ISO 4217 currencies. V1 supports **only `TRY`, `USD`, and `EUR`**, all using exactly 2 decimal places (`minor_unit_scale = 2`).

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `code` | `CHAR(3)` | NOT NULL | — | `PRIMARY KEY`, `CHECK (code IN ('TRY', 'USD', 'EUR'))` |
| `name` | `VARCHAR(64)` | NOT NULL | — | `'Turkish Lira'`, `'US Dollar'`, `'Euro'` |
| `minor_unit_scale` | `SMALLINT` | NOT NULL | `2` | `CHECK (minor_unit_scale = 2)` (V1 binding invariant) |
| `is_active` | `BOOLEAN` | NOT NULL | `TRUE` | Controls whether new accounts/transactions may use this currency |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Creation timestamp (UTC) |

**Initial Seed Data (in migration):** `TRY (2)`, `USD (2)`, `EUR (2)`.

---

### 3.3 `accounts`

Unified Chart of Accounts table holding both **customer deposit accounts** (multiple accounts per customer and currency are allowed) and **internal system GL accounts** (e.g., simulated funding reserve, fee revenue, suspense).

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `account_number` | `VARCHAR(34)` | NOT NULL | — | `UNIQUE`, human-readable identifier (e.g., `FL-USD-0000000001` or `SYS-RESERVE-USD`) |
| `user_id` | `UUID` | NULL | — | `FK -> users(id) ON DELETE RESTRICT`; `NOT NULL` for customer accounts, `NULL` for system GL accounts |
| `account_category` | `VARCHAR(20)` | NOT NULL | — | `CHECK (account_category IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE'))` |
| `account_type` | `VARCHAR(32)` | NOT NULL | — | `CHECK (account_type IN ('CUSTOMER_CHECKING', 'CUSTOMER_SAVINGS', 'SYSTEM_RESERVE', 'SYSTEM_FEE_REVENUE', 'SYSTEM_SUSPENSE'))` |
| `normal_balance` | `VARCHAR(6)` | NOT NULL | — | `CHECK (normal_balance IN ('DEBIT', 'CREDIT'))` |
| `currency_code` | `CHAR(3)` | NOT NULL | — | `FK -> currencies(code) ON DELETE RESTRICT` |
| `balance` | `NUMERIC(19, 2)` | NOT NULL | `0.00` | Materialized current balance in the account's normal-balance sign convention; mutated **only** by the controlled posting function |
| `allow_negative_balance` | `BOOLEAN` | NOT NULL | `FALSE` | `FALSE` for customer accounts; `TRUE` permitted only for system clearing/reserve accounts |
| `status` | `VARCHAR(20)` | NOT NULL | `'ACTIVE'` | `CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED'))` |
| `version` | `BIGINT` | NOT NULL | `0` | Optimistic lock version for non-financial metadata updates and change tracking |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Creation timestamp (UTC) |
| `updated_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Last modification timestamp (UTC) |

**Constraints:**
- `pk_accounts PRIMARY KEY (id)`
- `uq_accounts_account_number UNIQUE (account_number)`
- `fk_accounts_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE RESTRICT`
- `fk_accounts_currency FOREIGN KEY (currency_code) REFERENCES currencies(code) ON DELETE RESTRICT`
- `chk_accounts_balance_finite CHECK (balance <> 'NaN'::numeric AND balance <> 'Infinity'::numeric AND balance <> '-Infinity'::numeric)`
- `chk_accounts_balance_bounds CHECK (balance BETWEEN -999999999999999.99 AND 999999999999999.99)`
- `chk_accounts_non_negative_balance CHECK (allow_negative_balance = TRUE OR balance >= 0.00)`
- `chk_accounts_normal_balance_match`:
  ```sql
  CHECK (
    (account_category IN ('ASSET', 'EXPENSE') AND normal_balance = 'DEBIT') OR
    (account_category IN ('LIABILITY', 'EQUITY', 'REVENUE') AND normal_balance = 'CREDIT')
  )
  ```
- `chk_accounts_owner_and_type`:
  ```sql
  CHECK (
    (account_type IN ('CUSTOMER_CHECKING', 'CUSTOMER_SAVINGS')
      AND user_id IS NOT NULL
      AND account_category = 'LIABILITY'
      AND allow_negative_balance = FALSE)
    OR
    (account_type IN ('SYSTEM_RESERVE', 'SYSTEM_FEE_REVENUE', 'SYSTEM_SUSPENSE')
      AND user_id IS NULL)
  )
  ```
- `uq_accounts_system_type_currency`: Partial unique index `ON accounts (account_type, currency_code) WHERE user_id IS NULL` — guarantees at most one `SYSTEM_RESERVE`, `SYSTEM_FEE_REVENUE`, or `SYSTEM_SUSPENSE` account per currency. Multiple customer accounts per `(user_id, currency_code)` remain explicitly permitted.

---

### 3.4 `financial_transactions`

Header record representing a single atomic business event (transfer, opening funding, simulated deposit/withdrawal, or reversal). Explicitly binds `source_account_id` and `destination_account_id` so database-level deferred triggers can verify exact account identities and ledger semantics per transaction type.

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `reference_code` | `VARCHAR(64)` | NOT NULL | — | `UNIQUE`, external-facing transaction reference (e.g., `TXN-20261215-...`) |
| `transaction_type` | `VARCHAR(32)` | NOT NULL | — | `CHECK (transaction_type IN ('TRANSFER', 'OPENING_FUNDING', 'SIMULATED_DEPOSIT', 'SIMULATED_WITHDRAWAL', 'REVERSAL'))` |
| `status` | `VARCHAR(20)` | NOT NULL | `'PENDING'` | `CHECK (status IN ('PENDING', 'POSTED', 'FAILED', 'REVERSED'))` (no transaction may commit in `'PENDING'`) |
| `currency_code` | `CHAR(3)` | NOT NULL | — | `FK -> currencies(code) ON DELETE RESTRICT` |
| `amount` | `NUMERIC(19, 2)` | NOT NULL | — | Strictly positive, finite, `<= 999999999999999.99` |
| `source_account_id` | `UUID` | NOT NULL | — | `FK -> accounts(id) ON DELETE RESTRICT` — expected debit leg account (or original destination for `REVERSAL` of transfer) |
| `destination_account_id` | `UUID` | NOT NULL | — | `FK -> accounts(id) ON DELETE RESTRICT` — expected credit leg account (or original source for `REVERSAL` of transfer) |
| `description` | `VARCHAR(500)` | NULL | — | Optional memo/narrative |
| `initiated_by_user_id` | `UUID` | NOT NULL | — | `FK -> users(id) ON DELETE RESTRICT` |
| `reversal_of_transaction_id` | `UUID` | NULL | — | `FK -> financial_transactions(id) ON DELETE RESTRICT` |
| `failure_reason` | `VARCHAR(500)` | NULL | — | Populated only when `status = 'FAILED'` |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Creation timestamp (UTC) |
| `posted_at` | `TIMESTAMPTZ` | NULL | — | Set when transitioning to `POSTED` |
| `reversed_at` | `TIMESTAMPTZ` | NULL | — | Set when transitioning to `REVERSED` |

**Constraints:**
- `pk_financial_transactions PRIMARY KEY (id)`
- `uq_financial_transactions_reference UNIQUE (reference_code)`
- `fk_ft_currency FOREIGN KEY (currency_code) REFERENCES currencies(code) ON DELETE RESTRICT`
- `fk_ft_source_account FOREIGN KEY (source_account_id) REFERENCES accounts(id) ON DELETE RESTRICT`
- `fk_ft_destination_account FOREIGN KEY (destination_account_id) REFERENCES accounts(id) ON DELETE RESTRICT`
- `fk_ft_initiator FOREIGN KEY (initiated_by_user_id) REFERENCES users(id) ON DELETE RESTRICT`
- `fk_ft_reversal_of FOREIGN KEY (reversal_of_transaction_id) REFERENCES financial_transactions(id) ON DELETE RESTRICT`
- `chk_ft_amount_valid CHECK (amount <> 'NaN'::numeric AND amount <> 'Infinity'::numeric AND amount <> '-Infinity'::numeric AND amount > 0.00 AND amount <= 999999999999999.99)` *(Explicit `<> 'NaN'` is mandatory because in PostgreSQL `'NaN'::numeric > 0` evaluates to `TRUE`.)*
- `chk_ft_distinct_accounts CHECK (source_account_id <> destination_account_id)`
- `chk_ft_reversal_link`:
  ```sql
  CHECK (
    (transaction_type = 'REVERSAL' AND reversal_of_transaction_id IS NOT NULL) OR
    (transaction_type <> 'REVERSAL' AND reversal_of_transaction_id IS NULL)
  )
  ```
- `chk_ft_no_self_reversal CHECK (reversal_of_transaction_id IS NULL OR reversal_of_transaction_id <> id)`
- `chk_ft_status_timestamps`:
  ```sql
  CHECK (
    (status = 'PENDING'  AND posted_at IS NULL     AND reversed_at IS NULL     AND failure_reason IS NULL) OR
    (status = 'POSTED'   AND posted_at IS NOT NULL AND reversed_at IS NULL     AND failure_reason IS NULL) OR
    (status = 'REVERSED' AND posted_at IS NOT NULL AND reversed_at IS NOT NULL AND failure_reason IS NULL) OR
    (status = 'FAILED'   AND posted_at IS NULL     AND reversed_at IS NULL     AND failure_reason IS NOT NULL)
  )
  ```
- **Single-Reversal Guarantee (Partial Unique Index):**
  ```sql
  CREATE UNIQUE INDEX uq_ft_single_active_reversal
      ON financial_transactions (reversal_of_transaction_id)
      WHERE reversal_of_transaction_id IS NOT NULL AND status IN ('PENDING', 'POSTED');
  ```
  Prevents two concurrent or sequential reversal requests from reversing the same original transaction twice.

---

### 3.5 `ledger_entries`

Strictly append-only, immutable double-entry journal lines. Direct `INSERT`, `UPDATE`, `DELETE`, and `TRUNCATE` are denied to the runtime application role; rows are inserted exclusively by the controlled posting function while the parent transaction is in `PENDING` state.

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `transaction_id` | `UUID` | NOT NULL | — | `FK -> financial_transactions(id) ON DELETE RESTRICT` |
| `account_id` | `UUID` | NOT NULL | — | `FK -> accounts(id) ON DELETE RESTRICT` |
| `direction` | `VARCHAR(6)` | NOT NULL | — | `CHECK (direction IN ('DEBIT', 'CREDIT'))` |
| `amount` | `NUMERIC(19, 2)` | NOT NULL | — | Strictly positive, finite, `<= 999999999999999.99` |
| `currency_code` | `CHAR(3)` | NOT NULL | — | `FK -> currencies(code) ON DELETE RESTRICT` |
| `balance_after` | `NUMERIC(19, 2)` | NOT NULL | — | Finite snapshot of `accounts.balance` immediately after applying this entry in `entry_sequence` order |
| `entry_sequence` | `SMALLINT` | NOT NULL | — | `CHECK (entry_sequence >= 1)` — deterministic order within a transaction (`1`, `2`) |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Immutable posting timestamp (UTC) |

**Constraints:**
- `pk_ledger_entries PRIMARY KEY (id)`
- `fk_le_transaction FOREIGN KEY (transaction_id) REFERENCES financial_transactions(id) ON DELETE RESTRICT`
- `fk_le_account FOREIGN KEY (account_id) REFERENCES accounts(id) ON DELETE RESTRICT`
- `fk_le_currency FOREIGN KEY (currency_code) REFERENCES currencies(code) ON DELETE RESTRICT`
- `uq_le_tx_sequence UNIQUE (transaction_id, entry_sequence)`
- `chk_le_direction CHECK (direction IN ('DEBIT', 'CREDIT'))`
- `chk_le_amount_valid CHECK (amount <> 'NaN'::numeric AND amount <> 'Infinity'::numeric AND amount <> '-Infinity'::numeric AND amount > 0.00 AND amount <= 999999999999999.99)`
- `chk_le_balance_after_finite CHECK (balance_after <> 'NaN'::numeric AND balance_after <> 'Infinity'::numeric AND balance_after <> '-Infinity'::numeric)`

---

### 3.6 `idempotency_keys`

Stores scoped request fingerprints and cached responses for mutating financial endpoints. **In V1, financial idempotency records do not expire or delete automatically** (retained indefinitely for auditability and replay safety).

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `scope_user_id` | `UUID` | NOT NULL | — | `FK -> users(id) ON DELETE RESTRICT` — scopes key per authenticated caller |
| `operation_type` | `VARCHAR(40)` | NOT NULL | — | e.g., `'TRANSFER'`, `'OPENING_FUNDING'`, `'SIMULATED_DEPOSIT'`, `'SIMULATED_WITHDRAWAL'`, `'REVERSAL'` |
| `idempotency_key` | `VARCHAR(128)` | NOT NULL | — | Caller-supplied `Idempotency-Key` header (`CHECK (LENGTH(TRIM(idempotency_key)) > 0)`) |
| `request_hash` | `CHAR(64)` | NOT NULL | — | Lowercase hex SHA-256 of normalized, validated request fields (not raw JSON) |
| `status` | `VARCHAR(20)` | NOT NULL | `'IN_PROGRESS'` | `CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'FAILED'))` (never committed as `'IN_PROGRESS'`) |
| `transaction_id` | `UUID` | NULL | — | `FK -> financial_transactions(id) ON DELETE RESTRICT` |
| `response_status_code` | `SMALLINT` | NULL | — | HTTP status code to replay on duplicate request |
| `response_body` | `JSONB` | NULL | — | Serialized response payload to replay on duplicate request |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Creation timestamp (UTC) |
| `updated_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Completion timestamp (UTC) |

**Constraints:**
- `pk_idempotency_keys PRIMARY KEY (id)`
- `uq_idempotency_scope UNIQUE (scope_user_id, operation_type, idempotency_key)`
- `fk_idem_user FOREIGN KEY (scope_user_id) REFERENCES users(id) ON DELETE RESTRICT`
- `fk_idem_transaction FOREIGN KEY (transaction_id) REFERENCES financial_transactions(id) ON DELETE RESTRICT`
- `chk_idem_hash_hex CHECK (request_hash ~ '^[0-9a-f]{64}$')`
- `chk_idem_completed_response`:
  ```sql
  CHECK (
    (status = 'IN_PROGRESS' AND response_status_code IS NULL) OR
    (status IN ('COMPLETED', 'FAILED') AND response_status_code IS NOT NULL AND response_body IS NOT NULL)
  )
  ```

---

### 3.7 `audit_logs`

Strictly append-only operational and security audit log.

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `event_type` | `VARCHAR(64)` | NOT NULL | — | e.g., `'TRANSFER_POSTED'`, `'TRANSFER_FAILED'`, `'UNAUTHORIZED_ACCESS'`, `'ACCOUNT_FROZEN'`, `'REVERSAL_POSTED'` |
| `actor_user_id` | `UUID` | NULL | — | `FK -> users(id) ON DELETE RESTRICT` (`NULL` for system/scheduled jobs) |
| `actor_role` | `VARCHAR(20)` | NULL | — | Snapshot of actor role at event time (`'CUSTOMER'`, `'ADMIN'`, `'AUDITOR'`, `'SYSTEM'`) |
| `entity_type` | `VARCHAR(40)` | NOT NULL | — | e.g., `'ACCOUNT'`, `'FINANCIAL_TRANSACTION'`, `'RECONCILIATION_RUN'` |
| `entity_id` | `UUID` | NULL | — | Target entity identifier |
| `action` | `VARCHAR(32)` | NOT NULL | — | e.g., `'CREATE'`, `'POST'`, `'REVERSE'`, `'READ'`, `'FREEZE'` |
| `outcome` | `VARCHAR(16)` | NOT NULL | — | `CHECK (outcome IN ('SUCCESS', 'DENIED', 'FAILURE'))` |
| `correlation_id` | `VARCHAR(64)` | NULL | — | Request trace / MDC correlation ID |
| `ip_address` | `INET` | NULL | — | Caller IP address (if HTTP-triggered) |
| `metadata` | `JSONB` | NOT NULL | `'{}'::jsonb` | Structured context (never stores secrets or raw credentials) |
| `created_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Immutable event timestamp (UTC) |

---

### 3.8 `reconciliation_runs`

Tracks ledger-to-balance and trial-balance reconciliation executions and any detected discrepancies.

| Column | PostgreSQL Type | Nullable | Default | Constraints / Notes |
|---|---|---|---|---|
| `id` | `UUID` | NOT NULL | `gen_random_uuid()` | `PRIMARY KEY` |
| `started_at` | `TIMESTAMPTZ` | NOT NULL | `NOW()` | Run start time |
| `completed_at` | `TIMESTAMPTZ` | NULL | — | Run completion time |
| `status` | `VARCHAR(20)` | NOT NULL | `'RUNNING'` | `CHECK (status IN ('RUNNING', 'MATCHED', 'MISMATCH_DETECTED', 'ERROR'))` |
| `accounts_checked` | `INTEGER` | NOT NULL | `0` | `CHECK (accounts_checked >= 0)` |
| `discrepancies_found` | `INTEGER` | NOT NULL | `0` | `CHECK (discrepancies_found >= 0)` |
| `discrepancy_details` | `JSONB` | NULL | — | Array of `{accountId, materializedBalance, ledgerBalance, delta}` when mismatched |
| `triggered_by` | `VARCHAR(64)` | NOT NULL | — | `'SCHEDULED_JOB'` or `ADMIN:<user_id>` |

---

## 4. Database-Level Integrity Guarantees (Triggers, Deferred Constraints, Posting Functions & Roles)

PostgreSQL enforces financial integrity **even if application code contains bugs or raw SQL is executed under the runtime role**:

### 4.1 Immutability & Finalized-Transaction Entry Guards (`UPDATE`, `DELETE`, `TRUNCATE`, Late `INSERT`)
```sql
CREATE OR REPLACE FUNCTION ledger.prevent_row_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Table %.% is immutable; % operations are prohibited.', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION ledger.prevent_table_truncate()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Table %.% is immutable; TRUNCATE is prohibited.', TG_TABLE_SCHEMA, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$ LANGUAGE plpgsql;

-- Row-level UPDATE/DELETE protection
CREATE TRIGGER trg_ledger_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger.ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_row_mutation();

CREATE TRIGGER trg_audit_logs_immutable
    BEFORE UPDATE OR DELETE ON ledger.audit_logs
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_row_mutation();

CREATE TRIGGER trg_financial_transactions_no_delete
    BEFORE DELETE ON ledger.financial_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_row_mutation();

-- Statement-level TRUNCATE protection
CREATE TRIGGER trg_ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger.ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_table_truncate();

CREATE TRIGGER trg_audit_logs_no_truncate
    BEFORE TRUNCATE ON ledger.audit_logs
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_table_truncate();

CREATE TRIGGER trg_financial_transactions_no_truncate
    BEFORE TRUNCATE ON ledger.financial_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_table_truncate();

-- Prevent late entry insertion into finalized or FAILED transactions
CREATE OR REPLACE FUNCTION ledger.guard_ledger_entry_insert()
RETURNS TRIGGER AS $$
DECLARE
    v_tx_status    VARCHAR(20);
    v_tx_currency  CHAR(3);
    v_acc_currency CHAR(3);
BEGIN
    SELECT status, currency_code INTO v_tx_status, v_tx_currency
    FROM ledger.financial_transactions
    WHERE id = NEW.transaction_id;

    IF v_tx_status IS NULL THEN
        RAISE EXCEPTION 'Parent financial transaction % does not exist', NEW.transaction_id;
    END IF;
    IF v_tx_status <> 'PENDING' THEN
        RAISE EXCEPTION 'Cannot insert ledger entries into finalized or failed transaction % (status=%)',
            NEW.transaction_id, v_tx_status
            USING ERRCODE = 'restrict_violation';
    END IF;

    SELECT currency_code INTO v_acc_currency
    FROM ledger.accounts
    WHERE id = NEW.account_id;

    IF NEW.currency_code <> v_tx_currency OR NEW.currency_code <> v_acc_currency THEN
        RAISE EXCEPTION 'Currency mismatch: entry=%, tx=%, account=%',
            NEW.currency_code, v_tx_currency, v_acc_currency;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_entries_insert_guard
    BEFORE INSERT ON ledger.ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_ledger_entry_insert();
```

### 4.2 Transaction-Specific Deferred Integrity Verification (Commit-Time Enforcement)
Balanced debit/credit sums alone are insufficient (e.g., two balanced entries on the wrong accounts or wrong amounts would pass a naive sum check). Because entries are inserted while `financial_transactions.status = 'PENDING'` and the header transitions to `POSTED` within the same transaction, a **`DEFERRABLE INITIALLY DEFERRED` constraint trigger** on both `ledger_entries` and `financial_transactions` enforces the complete transaction-type contract at `COMMIT`:

| Transaction Type | Entry Count | Entry 1 (`DEBIT`) | Entry 2 (`CREDIT`) | Allowed Account Types / Categories | Amount & Currency Match |
|---|---|---|---|---|---|
| `OPENING_FUNDING` | Exact `2` | `source_account_id` | `destination_account_id` | Source: `SYSTEM_RESERVE` (`ASSET`); Dest: `CUSTOMER_*` (`LIABILITY`) | Both `entry.amount = ft.amount`, `entry.currency_code = ft.currency_code` |
| `SIMULATED_DEPOSIT` | Exact `2` | `source_account_id` | `destination_account_id` | Source: `SYSTEM_RESERVE` (`ASSET`); Dest: `CUSTOMER_*` (`LIABILITY`) | Both `entry.amount = ft.amount`, `entry.currency_code = ft.currency_code` |
| `TRANSFER` | Exact `2` | `source_account_id` | `destination_account_id` | Source: `CUSTOMER_*` (`LIABILITY`); Dest: `CUSTOMER_*` (`LIABILITY`), distinct | Both `entry.amount = ft.amount`, `entry.currency_code = ft.currency_code` |
| `SIMULATED_WITHDRAWAL` | Exact `2` | `source_account_id` | `destination_account_id` | Source: `CUSTOMER_*` (`LIABILITY`); Dest: `SYSTEM_RESERVE` (`ASSET`) | Both `entry.amount = ft.amount`, `entry.currency_code = ft.currency_code` |
| `REVERSAL` | Exact `2` (matches original) | `source_account_id` (= `orig.destination_account_id`) | `destination_account_id` (= `orig.source_account_id`) | Mirrors `orig` accounts with exact opposite `DEBIT`/`CREDIT` directions | `ft.amount = orig.amount`, `ft.currency_code = orig.currency_code`; each entry mirrors `orig` entry with opposite direction |

**Commit-Time Checks Enforced by `ledger.verify_transaction_integrity()`:**
1. **No Committed Incomplete Transactions:** If `ft.status = 'PENDING'` at `COMMIT`, raise an exception and abort the commit.
2. **Failed Transaction Purity:** If `ft.status = 'FAILED'`, verify `COUNT(ledger_entries) = 0`.
3. **Posted / Reversed Completeness & Exactness:**
   - Exact entry count (`COUNT(*) = 2` for V1 transaction types).
   - `SUM(DEBIT) = ft.amount` and `SUM(CREDIT) = ft.amount` (so `SUM(DEBIT) = SUM(CREDIT) = ft.amount`).
   - Exact single `DEBIT` entry with `account_id = ft.source_account_id`, `amount = ft.amount`, `currency_code = ft.currency_code`.
   - Exact single `CREDIT` entry with `account_id = ft.destination_account_id`, `amount = ft.amount`, `currency_code = ft.currency_code`.
   - Account types/categories match the transaction-type table above.
   - If `ft.transaction_type = 'REVERSAL'`:
     - Original transaction `orig` MUST have `status = 'REVERSED'`, `transaction_type <> 'REVERSAL'`, `orig.amount = ft.amount`, `orig.currency_code = ft.currency_code`.
     - Exact 1-to-1 mirror check: `NOT EXISTS` any entry in `orig` lacking an opposite-direction entry in `ft` with identical `(account_id, amount, currency_code)` (and vice versa).
4. **No Committed `IN_PROGRESS` Idempotency Keys:** A deferred constraint trigger on `ledger.idempotency_keys` rejects any row still in `status = 'IN_PROGRESS'` at `COMMIT`.

```sql
CREATE CONSTRAINT TRIGGER trg_ledger_entries_integrity
    AFTER INSERT ON ledger.ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_transaction_integrity();

CREATE CONSTRAINT TRIGGER trg_ft_integrity
    AFTER INSERT OR UPDATE OF status ON ledger.financial_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_transaction_integrity();
```

### 4.3 Forward-Only Transaction State Machine & Immutable Core Fields
A `BEFORE UPDATE` trigger on `ledger.financial_transactions` enforces:
- Allowed status transitions only: `PENDING -> POSTED`, `PENDING -> FAILED`, `POSTED -> REVERSED`.
- Terminal states `FAILED` and `REVERSED` cannot transition further.
- Core financial columns (`reference_code`, `transaction_type`, `currency_code`, `amount`, `source_account_id`, `destination_account_id`, `initiated_by_user_id`, `reversal_of_transaction_id`, `created_at`) are immutable after `INSERT`.

### 4.4 Controlled Atomic Posting Mechanism (`SECURITY DEFINER` Functions)
To prevent arbitrary direct updates to `accounts.balance` or uncoordinated raw inserts into `ledger_entries`, **all financial postings execute exclusively through controlled PostgreSQL functions** owned by `ledger_migrator`:

- `ledger.post_financial_transaction(p_scope_user_id, p_idempotency_key, p_request_hash, p_reference_code, p_transaction_type, p_source_account_id, p_destination_account_id, p_currency_code, p_amount NUMERIC, p_description, p_correlation_id, p_ip_address)`
- `ledger.post_reversal_transaction(p_admin_user_id, p_idempotency_key, p_request_hash, p_reference_code, p_original_tx_id, p_description, p_correlation_id, p_ip_address)`

**Security Hardening for `SECURITY DEFINER`:**
- Declared with `SECURITY DEFINER SET search_path = pg_catalog, ledger, pg_temp` (prevents search_path hijacking / trojan object shadowing).
- Every table, function, and type reference inside the function body is **explicitly schema-qualified** (`ledger.accounts`, `ledger.ledger_entries`, `pg_catalog.trunc`, etc.).
- Minimal execution privileges:
  ```sql
  REVOKE ALL ON FUNCTION ledger.post_financial_transaction(...) FROM PUBLIC;
  GRANT EXECUTE ON FUNCTION ledger.post_financial_transaction(...) TO ledger_runtime;
  REVOKE ALL ON FUNCTION ledger.post_reversal_transaction(...) FROM PUBLIC;
  GRANT EXECUTE ON FUNCTION ledger.post_reversal_transaction(...) TO ledger_runtime;
  ```
- **Precision & Scale Coercion Defense:** The `p_amount` parameter is typed as unconstrained `NUMERIC` (not `NUMERIC(19,2)`) so PostgreSQL does **not** silently round inputs like `10.126` before entering the function. Inside the function, explicit checks reject `NULL`, `'NaN'`, `'Infinity'`, `'-Infinity'`, values where `p_amount <> pg_catalog.trunc(p_amount, 2)`, values `<= 0`, and values `> 999999999999999.99`.
- **Deterministic Per-Account Posting Order & `balance_after` Semantics:**
  1. Lock participating accounts in deterministic `ORDER BY id ASC FOR UPDATE`.
  2. Insert `financial_transactions` in `PENDING` state.
  3. Compute and apply entry `1` (`DEBIT` `source_account_id`): update `accounts.balance` (applying `+/- amount` per `normal_balance`) and increment `version`, capturing the resulting `balance_after` into `ledger_entries` (`entry_sequence = 1`).
  4. Compute and apply entry `2` (`CREDIT` `destination_account_id`): update `accounts.balance` and increment `version`, capturing the resulting `balance_after` into `ledger_entries` (`entry_sequence = 2`).
  5. Transition `financial_transactions` `PENDING -> POSTED` (and for reversals, `orig` `POSTED -> REVERSED`), finalize `idempotency_keys` (`status = 'COMPLETED'`), and insert the atomic `audit_logs` success record.
  6. If a deterministic business failure occurs (e.g., `INSUFFICIENT_FUNDS`, `ACCOUNT_FROZEN`, `ACCOUNT_CLOSED`), record `financial_transactions` as `FAILED` (with zero ledger entries), finalize `idempotency_keys` as `FAILED` with the `422` response payload, and insert the atomic `audit_logs` failure record.
- **Role of Reconciliation:** `reconciliation_runs` is strictly an **independent detective verification control**, never the primary mechanism maintaining balance integrity.

### 4.5 Database Roles, Privilege Separation & Trust Boundary

All FinLedger objects reside in a dedicated schema `ledger` (never `public`).

| Database Role | Purpose | Privileges | Explicitly Denied |
|---|---|---|---|
| `finledger` | Administrative / bootstrap superuser role (`ops/provision.sql`) | Provisions roles (`ledger_migrator`, `ledger_runtime`), creates `ledger` schema, rotates credentials under the `admin` Compose profile. | Never used by `migrate` or runtime Spring Boot `app` containers. |
| `ledger_migrator` | Flyway schema migrations & DDL ownership | Owns `ledger` schema, tables, triggers, constraints, and `SECURITY DEFINER` posting functions. Used **only** during controlled deployment/migration runs. | Never used by runtime Spring Boot connection pools. |
| `ledger_runtime` | Runtime Spring Boot application role (HikariCP) | `USAGE` on `ledger`; `SELECT` on all tables; `INSERT, UPDATE` on `users`, `reconciliation_runs`; `INSERT` on `accounts` (initial `balance = 0.00` only via `CHECK`/default), `audit_logs`, `idempotency_keys`; **column-level `UPDATE (status, updated_at, version)` ONLY** on `accounts`; `EXECUTE` on `ledger.post_financial_transaction` and `ledger.post_reversal_transaction`. | **No** `UPDATE` on `accounts.balance` or accounting metadata; **no** `INSERT/UPDATE/DELETE/TRUNCATE` on `ledger_entries`; **no** `UPDATE/DELETE/TRUNCATE` on `audit_logs` or `financial_transactions`; **no** `CREATE`, `ALTER`, `DROP`, `TRIGGER`, or table ownership (cannot `DISABLE TRIGGER` or alter functions). |

**Privileged Database Administrator (DBA) Trust Boundary:**  
PostgreSQL `SUPERUSER` / administrative role (`finledger`) and `ledger_migrator` credentials sit **outside the runtime application threat model**. A superuser or table owner can technically disable triggers or alter tables; protecting these credentials relies on infrastructure/DBA governance (separate vault-managed credentials, CI/CD-only migration execution, PostgreSQL connection audit logging, and periodic `reconciliation_runs` to detect out-of-band tampering).

---

## 5. Indexing Strategy

Indexes are chosen strictly for high-frequency query paths, foreign key joins, and uniqueness enforcement—avoiding speculative over-indexing on write-heavy tables.

| Table | Index Name | Definition | Purpose |
|---|---|---|---|
| `users` | `uq_users_email_lower` | `UNIQUE (LOWER(email))` | Case-insensitive login & duplicate prevention |
| `accounts` | `idx_accounts_user_id` | `(user_id) WHERE user_id IS NOT NULL` | List all accounts owned by a customer |
| `accounts` | `uq_accounts_system_type_currency` | `UNIQUE (account_type, currency_code) WHERE user_id IS NULL` | O(1) lookup & uniqueness of system GL accounts |
| `financial_transactions` | `uq_ft_single_active_reversal` | `UNIQUE (reversal_of_transaction_id) WHERE reversal_of_transaction_id IS NOT NULL AND status IN ('PENDING', 'POSTED')` | Prevent duplicate reversals atomically |
| `financial_transactions` | `idx_ft_initiator_created` | `(initiated_by_user_id, created_at DESC)` | Customer transaction history pagination |
| `financial_transactions` | `idx_ft_status_created` | `(status, created_at DESC)` | Operational monitoring of `FAILED` / `POSTED` transactions |
| `ledger_entries` | `idx_le_account_created` | `(account_id, created_at DESC, entry_sequence DESC)` | Account statement / history queries (primary read path) |
| `ledger_entries` | `idx_le_transaction_id` | `(transaction_id)` | Fast join for transaction detail & deferred integrity trigger |
| `idempotency_keys` | `uq_idempotency_scope` | `UNIQUE (scope_user_id, operation_type, idempotency_key)` | Atomic deduplication & row-level concurrency serialization |
| `audit_logs` | `idx_audit_entity` | `(entity_type, entity_id, created_at DESC)` | Audit trail lookup by account or transaction |
| `audit_logs` | `idx_audit_actor_created` | `(actor_user_id, created_at DESC) WHERE actor_user_id IS NOT NULL` | Security investigation by user |
| `audit_logs` | `idx_audit_correlation_id` | `(correlation_id) WHERE correlation_id IS NOT NULL` | Request trace correlation |
| `reconciliation_runs` | `idx_recon_started_at` | `(started_at DESC)` | Latest reconciliation status dashboard |

---

## 6. Proposed Migration Order (Flyway)

Migrations execute exclusively as `ledger_migrator` in the `ledger` schema (provisioned beforehand by `finledger` via `ops/provision.sql`), strictly forward-only, preserving `V1__initialize_infrastructure.sql`:

| Version | Migration File | Contents |
|---|---|---|
| `V1` | `V1__initialize_infrastructure.sql` *(existing baseline)* | Verify connection and establish `ledger.flyway_schema_history` (checksum `1160129754` preserved). |
| `V2` | `V2__create_currencies_and_users.sql` | Create `currencies` (`TRY`, `USD`, `EUR` with `minor_unit_scale = 2`) and `users` tables + indexes in `ledger`. |
| `V3` | `V3__create_accounts.sql` | Create `accounts` table, finite/bounds/non-negative/category check constraints, indexes, and seed system GL accounts (`SYS-RESERVE-{TRY,USD,EUR}`, `SYS-FEE-REVENUE-{TRY,USD,EUR}`, `SYS-SUSPENSE-{TRY,USD,EUR}`). |
| `V4` | `V4__create_financial_transactions_and_ledger.sql` | Create `financial_transactions` (with `source_account_id`, `destination_account_id`) and `ledger_entries` tables, foreign keys, partial unique index for reversals, and indexes. |
| `V5` | `V5__create_idempotency_audit_and_reconciliation.sql` | Create `idempotency_keys` (no expiry in V1), `audit_logs`, and `reconciliation_runs` tables + indexes. |
| `V6` | `V6__create_integrity_triggers_and_posting_functions.sql` | Install `UPDATE`/`DELETE`/`TRUNCATE` immutability triggers, late-insert guard, transaction-specific deferred integrity triggers, state-machine guard, and hardened `SECURITY DEFINER` posting functions (`post_financial_transaction`, `post_reversal_transaction`). |
| `R` | `R__grant_ledger_runtime_privileges.sql` | Idempotently grant least-privilege permissions to `ledger_runtime` (column-level `UPDATE` on `accounts`, `EXECUTE` on posting functions, explicit revoke of direct writes to `ledger_entries` and `accounts.balance`). |

---

## 7. Explicit Limitations

1. **V1 Currency Scope (TRY, USD, EUR Only, 2 Decimal Places):** Cross-currency transfers, FX conversion, and non-2-decimal currencies are out of scope in V1.
2. **No Partitioning in V1:** `ledger_entries`, `idempotency_keys`, and `audit_logs` are unpartitioned single tables. Because financial idempotency keys are retained indefinitely in V1, long-term table growth will eventually warrant time-based partitioning or archival policies in a future version.
3. **No Two-Phase Authorization / Holds:** FinLedger models immediate settlement (`PENDING -> POSTED` inside one atomic DB transaction) rather than card-style pending holds (`available_balance` vs `ledger_balance`).
4. **No External Payment Rails or Real Money:** All funding and withdrawals are simulated against `SYSTEM_RESERVE` GL accounts.
5. **Single-Node PostgreSQL Consistency:** Locking and deferred-trigger guarantees assume a single primary PostgreSQL 17 instance.
6. **Privileged DBA Trust Boundary:** Runtime immutability guarantees hold against `ledger_runtime`; superuser and `ledger_migrator` accounts are governed by infrastructure access controls and out-of-band reconciliation rather than database triggers alone.
