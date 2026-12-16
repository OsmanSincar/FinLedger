# FinLedger — Financial Domain Architecture

> **Status:** Revised for Technical Lead Re-Review (TASK-002A-R1)  
> **Task:** TASK-002A-R1 — Financial Domain & Database Architecture Review Fixes  
> **Target Stack:** Java 21 · Spring Boot · PostgreSQL 17 (Modular Monolith)  
> **Scope:** Simulation-only core banking transaction engine (no real money, no external banking connections)

---

## 1. Domain Overview & Accounting Model

FinLedger operates a **double-entry core ledger** modeled from the **financial institution's (bank's) perspective**, matching real-world core banking systems:

- **Customer Deposit Accounts (`LIABILITY`):** Represent funds the institution owes to the customer. Their **normal balance is `CREDIT`**.
  - A **`CREDIT`** entry **increases** a customer's balance (the bank owes the customer more).
  - A **`DEBIT`** entry **decreases** a customer's balance (the bank owes the customer less).
- **System Reserve / Funding Accounts (`ASSET`):** Represent the institution's simulated central-bank / vault reserve (`SYS-RESERVE-{CCY}`). Their **normal balance is `DEBIT`**.
  - A **`DEBIT`** entry **increases** the reserve balance.
  - A **`CREDIT`** entry **decreases** the reserve balance.
- **System Fee Revenue Accounts (`REVENUE`, normal balance `CREDIT`) & Suspense Accounts (`LIABILITY`, normal balance `CREDIT`):** Pre-modeled in the Chart of Accounts for extensibility without schema redesign.

### 1.1 Fundamental Accounting Equation
Across every currency $c$ in the ledger at any committed point in time:

$$\sum \text{Assets}_c = \sum \text{Liabilities}_c + \sum \text{Equity}_c + (\sum \text{Revenue}_c - \sum \text{Expenses}_c)$$

Equivalently, for every transaction $T$ and globally across the entire ledger:

$$\sum_{e \in T,\ \text{DEBIT}} e.\text{amount} = \sum_{e \in T,\ \text{CREDIT}} e.\text{amount}$$

### 1.2 Standard Double-Entry Posting Rules

| Operation | Transaction Type | Debit Leg | Credit Leg | Balance Effect |
|---|---|---|---|---|
| **Opening Balance / Simulated Deposit** | `OPENING_FUNDING` / `SIMULATED_DEPOSIT` | `SYS-RESERVE-{CCY}` (`ASSET`, +amount) | Customer Account (`LIABILITY`, +amount) | Reserve +$X$, Customer +$X$ |
| **Customer-to-Customer Transfer** | `TRANSFER` | Source Customer (`LIABILITY`, -amount) | Destination Customer (`LIABILITY`, +amount) | Source -$X$, Destination +$X$ |
| **Simulated Withdrawal** | `SIMULATED_WITHDRAWAL` | Customer Account (`LIABILITY`, -amount) | `SYS-RESERVE-{CCY}` (`ASSET`, -amount) | Customer -$X$, Reserve -$X$ |
| **Transfer Reversal** | `REVERSAL` | Original Destination (`LIABILITY`, -amount) | Original Source (`LIABILITY`, +amount) | Destination -$X$, Source +$X$ |

### 1.3 Monetary Representation, Precision & Boundary Guarantees (FIN-D06)
- **V1 Supported Currencies:** Exclusively **`TRY`**, **`USD`**, and **`EUR`** — all with **exactly 2 decimal places** (`minor_unit_scale = 2`). No foreign exchange and no cross-currency transfers in V1.
- **Canonical Java Representation:** Immutable `Money` value object wrapping `BigDecimal` + `CurrencyCode` (`TRY | USD | EUR`), canonicalized via `amount.stripTrailingZeros()` scale check (`scale() <= 2`) followed by `amount.setScale(2, RoundingMode.UNNECESSARY)`. Never `double` or `float`.
- **Maximum Amount & Overflow Bounds:**
  - Maximum single transaction amount: **`999,999,999,999,999.99`** ($10^{15} - 0.01$).
  - Minimum single transaction amount: **`0.01`**.
  - Account balance ceiling/floor: `[-999,999,999,999,999.99, +999,999,999,999,999.99]` (fits well within `NUMERIC(19, 2)` max `99,999,999,999,999,999.99`, preventing silent overflow on cumulative postings; overflow beyond bounds fails explicitly with `422` / DB check violation).
- **Rounding Policy:** Values requiring rounding (e.g., `10.125`, `10.001`) are **rejected before database posting** with `400 Bad Request`. No implicit rounding occurs anywhere in V1.
- **Precision Guarantees Across All Three Boundaries:**
  1. **Application Boundary:** Deserialize monetary values from JSON strings (or exact `BigDecimal` parser rejecting binary floats), reject `NaN`/`Infinity`, reject `scale() > 2` (after `stripTrailingZeros()`, so `"100"`, `"100.0"`, `"100.00"` all normalize to canonical `"100.00"` while `"100.001"` is rejected), enforce `[0.01, 999999999999999.99]`.
  2. **PostgreSQL Function Boundary (`ledger.post_financial_transaction`):** Accepts `p_amount NUMERIC` (unconstrained scale) to defeat PostgreSQL's silent scale coercion on `NUMERIC(19, 2)` parameters (`10.126::NUMERIC(19,2)` would otherwise silently round to `10.13`). Explicitly rejects `NULL`, `'NaN'`, `'Infinity'`, `'-Infinity'`, values where `p_amount <> pg_catalog.trunc(p_amount, 2)`, and out-of-range values before casting to `NUMERIC(19, 2)`.
  3. **Storage Boundary (`NUMERIC(19, 2)`):** Columns enforce `NUMERIC(19, 2)` with explicit finite checks (`<> 'NaN'::numeric AND <> 'Infinity'::numeric AND <> '-Infinity'::numeric` — mandatory because `'NaN'::numeric > 0` evaluates to `TRUE` in PostgreSQL) and range checks.

---

## 2. Financial Invariants (PostgreSQL vs. Application Enforcement)

Clear separation between invariants enforced **hard at the database layer** and invariants enforced **at the application/domain layer**:

| # | Financial Invariant | Enforced By | Mechanism |
|---|---|---|---|
| 1 | **Transaction-Specific Double-Entry Integrity:** Exact entry count (`2`), exact `source_account_id`/`destination_account_id`, exact `DEBIT`/`CREDIT` directions, `entry.amount = ft.amount`, matching currencies, allowed account categories, exact reversal mirroring, and no committed `PENDING` transactions. | **PostgreSQL (Primary)** + Posting Function | `DEFERRABLE INITIALLY DEFERRED` constraint triggers (`trg_ledger_entries_integrity`, `trg_ft_integrity`) evaluated at `COMMIT`. |
| 2 | **Immutable Ledger, Audit & Finalized Transactions:** `UPDATE`, `DELETE`, `TRUNCATE` blocked; no late `INSERT` into `POSTED`/`REVERSED`/`FAILED` transactions; runtime role cannot disable triggers or alter tables. | **PostgreSQL (Primary)** | Row + statement triggers (`prevent_row_mutation`, `prevent_table_truncate`, `guard_ledger_entry_insert`) + `ledger_migrator` vs `ledger_runtime` role separation. |
| 3 | **Controlled Atomic Materialized Balance:** `accounts.balance` and `ledger_entries` can only be mutated together by the hardened `SECURITY DEFINER` posting function (`ledger_runtime` has no direct `UPDATE` on `accounts.balance` or `INSERT` on `ledger_entries`). | **PostgreSQL (Primary)** | Column-level privilege revocation on `accounts` + `SECURITY DEFINER` posting functions with fixed `search_path = pg_catalog, ledger, pg_temp`. |
| 4 | **Non-Negative Customer Balance:** Customer accounts can never drop below `0.00`. | **PostgreSQL (Primary)** + Posting Function | `CHECK (allow_negative_balance = TRUE OR balance >= 0.00)` on `accounts`, plus deterministic `FAILED` handling in posting function for `422 INSUFFICIENT_FUNDS`. |
| 5 | **Exact 2-Decimal Finite Positive Amounts (TRY/USD/EUR):** Finite, `> 0.00`, `<= 999999999999999.99`, zero scale coercion. | **Application + PG Function + Storage** | Canonical `BigDecimal` + unconstrained `NUMERIC` function guard (`TRUNC(p_amount, 2)`) + `CHECK` constraints rejecting `NaN`/`Infinity`. |
| 6 | **Single Reversal per Transaction:** A `POSTED` transaction may be reversed at most once; reversals fail with `422` if recipient has insufficient funds (no admin overdraft override). | **PostgreSQL (Primary)** + Posting Function | Partial unique index `uq_ft_single_active_reversal` + customer non-negative balance check. |
| 7 | **Forward-Only Transaction State Machine:** Only `PENDING -> POSTED`, `PENDING -> FAILED`, `POSTED -> REVERSED`. | **PostgreSQL (Primary)** | `BEFORE UPDATE` state-transition guard trigger on `financial_transactions`. |
| 8 | **Scoped Indefinite Idempotency Uniqueness (V1):** One execution per `(scope_user_id, operation_type, idempotency_key)`; no automatic expiry in V1. | **PostgreSQL (Primary)** + Application | `UNIQUE (scope_user_id, operation_type, idempotency_key)` + `INSERT ... ON CONFLICT DO NOTHING` + normalized field SHA-256 hash. |
| 9 | **No Self-Transfers:** `source_account_id <> destination_account_id`. | **PostgreSQL + Application** | `CHECK (source_account_id <> destination_account_id)` on `financial_transactions` + domain validation. |
| 10 | **Account Active Status:** Only `ACTIVE` accounts may participate in new transfers (`FROZEN` / `CLOSED` rejected). | **Posting Function + Application** | Checked after acquiring `FOR UPDATE` row locks on both accounts. |
| 11 | **Authorization & Ownership (Including Replay):** Customers can only debit/read accounts they own; only `ADMIN` can fund/reverse/freeze; authorization is verified **before** replaying cached idempotency responses. | **Application** | Spring Security (stateless JWT in security phase) + explicit domain ownership guard before posting or replay. |
| 12 | **Independent Balance Verification:** `accounts.balance == SUM(signed ledger_entries)`. | **Reconciliation Job (Detective Control)** | Independent `REPEATABLE READ READ ONLY` verification in `reconciliation_runs` (not the primary integrity mechanism). |

---

## 3. Transaction Lifecycle & State Machine

```mermaid
stateDiagram-v2
    [*] --> PENDING : Request accepted & validated
    PENDING --> POSTED : Locks acquired, balance sufficient,\nentries inserted & balanced
    PENDING --> FAILED : Business rule rejection\n(e.g. insufficient funds, frozen account)
    POSTED --> REVERSED : Compensating REVERSAL transaction\nposted atomically
    FAILED --> [*]
    REVERSED --> [*]
```

- **`PENDING`:** Transient state created at the start of atomic execution (never left committed in `PENDING` for synchronous transfers; if a crash occurs before `COMMIT`, PostgreSQL rolls back the entire transaction).
- **`POSTED`:** Final settled state. Ledger entries are committed and balances updated.
- **`FAILED`:** Terminal business-failure state (zero ledger entries). Committed together with the `idempotency_keys` record so duplicate retries deterministically replay the business rejection.
- **`REVERSED`:** Terminal state reached only when a linked `REVERSAL` transaction reaches `POSTED` in the same database transaction. Original `ledger_entries` remain untouched.

---

## 4. Transaction Sequence Diagrams

### 4.1 Atomic Transfer Execution (Controlled Posting Function + Idempotency + Atomic Audit)

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant API as TransferController
    participant Retry as RetryFacade (Non-TX)
    participant Svc as TransferService (@Transactional)
    participant DB as PostgreSQL 17 (ledger_runtime)
    participant Audit as PostTxAuditService (Non-Nested)

    Client->>API: POST /api/v1/transfers<br/>Header: Idempotency-Key: K1
    API->>API: Validate DTO, parse canonical Money (2 decimals),<br/>compute SHA-256 of normalized validated fields
    API->>Retry: executeWithDeadlockRetry(userId, K1, reqHash, cmd)
    Retry->>Svc: executeTransfer(userId, K1, reqHash, cmd)
    Svc->>DB: BEGIN TRANSACTION (READ COMMITTED)<br/>SET LOCAL lock_timeout = '3000ms'
    Svc->>Svc: Verify caller ACTIVE & authorized for srcAccount (ownership check)

    Svc->>DB: INSERT INTO ledger.idempotency_keys (userId, 'TRANSFER', K1, reqHash, 'IN_PROGRESS')<br/>ON CONFLICT (scope_user_id, operation_type, idempotency_key) DO NOTHING RETURNING id
    alt 0 rows returned (Duplicate Key — TX still healthy, NOT aborted)
        DB-->>Svc: Unblocks once in-flight T1 commits; returns 0 rows
        Svc->>DB: SELECT request_hash, status, response_status_code, response_body<br/>FROM ledger.idempotency_keys WHERE (userId, 'TRANSFER', K1)
        alt request_hash != reqHash
            Svc->>DB: ROLLBACK
            Retry->>Audit: recordDenied(IDEMPOTENCY_CONFLICT) [after TX ends]
            Retry-->>Client: 409 Conflict (IDEMPOTENCY_KEY_CONFLICT)
        else request_hash == reqHash (Auth already verified!)
            Svc->>DB: ROLLBACK
            Retry-->>Client: Replay cached response_status_code & response_body
        end
    end

    Svc->>DB: CALL/SELECT ledger.post_financial_transaction(...) [SECURITY DEFINER]<br/>1. Validate finite 2-decimal p_amount<br/>2. SELECT accounts ORDER BY id ASC FOR UPDATE<br/>3. Check ACTIVE, currency, balance<br/>4. Post PENDING -> ledger_entries -> accounts.balance -> POSTED (or FAILED)<br/>5. Finalize idempotency_keys & insert atomic audit_logs row
    Svc->>DB: COMMIT (Deferred triggers verify transaction-type integrity & no PENDING rows)
    alt Transient 40P01 / 55P03 Failure
        DB-->>Svc: Error -> ROLLBACK (no key consumed)
        Retry->>Retry: Backoff + jitter, start FRESH @Transactional (max 3 attempts)
    else Committed (POSTED or deterministic FAILED)
        DB-->>Svc: COMMIT OK (audit_logs committed atomically)
        Retry-->>Client: 201 Created (or 422 Unprocessable Entity for deterministic failure)
    end
```

### 4.2 Transaction Reversal Flow

```mermaid
sequenceDiagram
    autonumber
    participant Admin
    participant Retry as RetryFacade (Non-TX)
    participant Svc as ReversalService (@Transactional)
    participant DB as PostgreSQL 17 (ledger_runtime)
    participant Audit as PostTxAuditService (Non-Nested)

    Admin->>Retry: POST /api/v1/transactions/{txId}/reverse<br/>Header: Idempotency-Key: R1
    Retry->>Svc: executeReversal(adminId, R1, reqHash, txId)
    Svc->>DB: BEGIN TRANSACTION (READ COMMITTED)
    Svc->>Svc: Verify caller ACTIVE & holds ADMIN role (before replay or posting)
    Svc->>DB: INSERT INTO ledger.idempotency_keys ... ON CONFLICT DO NOTHING RETURNING id
    alt Duplicate Key (0 rows returned)
        Svc->>DB: SELECT cached record -> verify hash (409 on mismatch, else replay)
    end
    Svc->>DB: SELECT ledger.post_reversal_transaction(...) [SECURITY DEFINER]<br/>1. Lock original tx FOR UPDATE (verify POSTED & non-reversal)<br/>2. Lock accounts ORDER BY id ASC FOR UPDATE<br/>3. Verify recipient has sufficient balance (422 if insufficient; no overdraft override)<br/>4. Insert REVERSAL tx + exact opposite entries + update balances + mark orig REVERSED<br/>5. Finalize idempotency_keys + insert atomic audit_logs row
    Svc->>DB: COMMIT (Deferred triggers verify exact 1-to-1 reversal mirror)
    DB-->>Svc: COMMIT OK
    Retry-->>Admin: 201 Created (or 422 INSUFFICIENT_FUNDS)
```

---

## 5. Concurrency Control & Deadlock Strategy

### 5.1 Isolation Level & Pessimistic Locking
- **Isolation Level:** PostgreSQL `READ COMMITTED` paired with explicit `SELECT ... FOR UPDATE` row locks on participating `accounts` inside the controlled posting function.
- **Why not `SERIALIZABLE`?** `SERIALIZABLE` (SSI) introduces unpredictable serialization failures (`40001`) even on non-overlapping index pages and adds higher retry overhead under hot-account contention (e.g., `SYS-RESERVE-USD`). `READ COMMITTED` + `FOR UPDATE` provides deterministic row-level serialization with minimal lock scope.

### 5.2 Deterministic Lock Ordering
Before reading balances or mutating accounts, all participating `account_id` UUIDs are deduplicated and sorted in **strict ascending UUID order** (`ORDER BY id ASC`) in a single query:
```sql
SELECT id, user_id, currency_code, balance, status, allow_negative_balance, normal_balance
FROM ledger.accounts
WHERE id IN (:id1, :id2)
ORDER BY id ASC
FOR UPDATE;
```
**Proof of Deadlock Freedom for Pairwise Transfers:**  
If Transaction $T_1$ transfers `A -> B` and Transaction $T_2$ simultaneously transfers `B -> A`, both acquire a lock on $\min(A, B)$ first and $\max(A, B)$ second. A cycle in the wait-for graph cannot form.

### 5.3 Lock Timeouts & Deadlock Retry Policy
- Every financial transaction sets transaction-local timeouts:
  - `SET LOCAL lock_timeout = '3000ms'`
  - `SET LOCAL statement_timeout = '10000ms'`
- If PostgreSQL raises `40P01` (`deadlock_detected`) or `55P03` (`lock_not_available`), an outer **non-transactional** retry facade catches the exception **after the original transaction has fully rolled back** and retries up to **3 attempts** in a **fresh `@Transactional` boundary** with exponential backoff + jitter (`50ms`, `150ms`, `350ms`). Because the aborted attempt rolled back completely, no idempotency key was permanently consumed and retrying is completely safe.

---

## 6. Idempotency Strategy (FIN-D04)

1. **Mandatory Header:** All mutating financial endpoints (`POST /transfers`, `POST /funding`, `POST /reversals`) require an `Idempotency-Key` header (1–128 non-whitespace chars). Missing keys return `400 Bad Request`.
2. **Scope & Indefinite V1 Retention:** Scoped by `(scope_user_id, operation_type, idempotency_key)`. **In V1, financial idempotency keys do not expire or delete automatically** — records are retained permanently for auditability and replay safety.
3. **Normalized Validated Field Fingerprinting (Not Raw JSON):**
   - Never hash raw HTTP request bodies (whitespace, field ordering, or equivalent numeric literals like `"100"`, `"100.0"`, and `"100.00"` would produce false conflicts).
   - Hash a canonical UTF-8 representation of **validated, normalized domain fields**:
     `operationType | sourceAccountId | destinationAccountId | currencyCode | canonicalAmount.setScale(2, UNNECESSARY).toPlainString() | trimmedDescriptionOrEmpty`
   - Numerically equivalent inputs (`100`, `100.0`, `100.00`) all normalize to `"100.00"` and produce identical SHA-256 digests.
4. **Authorization Before Replay:** Before replaying any cached response, the service **must** verify that the caller is still authenticated, `ACTIVE` (not `SUSPENDED`/`CLOSED`), and authorized for the operation/resource (e.g., still owns the source account or holds `ADMIN` role). Revoked or unauthorized callers receive `403 Forbidden`, never a cached payload.
5. **Concurrent Duplicate Handling Without Aborted PostgreSQL Transactions:**
   - Never rely on catching a PostgreSQL `23505` (`unique_violation`) inside an active transaction and continuing to issue queries—PostgreSQL marks the entire transaction aborted (`25P02`) after any unhandled constraint error.
   - Instead, execute:
     ```sql
     INSERT INTO ledger.idempotency_keys (scope_user_id, operation_type, idempotency_key, request_hash, status)
     VALUES (:userId, :opType, :key, :reqHash, 'IN_PROGRESS')
     ON CONFLICT (scope_user_id, operation_type, idempotency_key) DO NOTHING
     RETURNING id;
     ```
   - **Behavior under concurrency:** If T1 holds an uncommitted insert for the same `(scope_user_id, operation_type, idempotency_key)`, PostgreSQL blocks T2 on the unique index tuple until T1 finishes:
     - If T1 **commits**, T2's `ON CONFLICT DO NOTHING` returns **0 rows** while keeping T2's transaction healthy. T2 immediately executes `SELECT ... FROM ledger.idempotency_keys` to read T1's committed record:
       - `existing.request_hash == incoming.request_hash` -> replay exact `response_status_code` & `response_body`.
       - `existing.request_hash != incoming.request_hash` -> roll back and return **HTTP `409 Conflict`** (`IDEMPOTENCY_KEY_CONFLICT`).
     - If T1 **rolls back** (crash, deadlock, transient DB error), T2's `INSERT` succeeds cleanly and returns the new `id`—no zombie `IN_PROGRESS` lock is left behind.
6. **Deterministic Business Failures vs. Transient Infrastructure Failures:**
   - **Deterministic business failures** (`INSUFFICIENT_FUNDS`, `ACCOUNT_FROZEN`, `ACCOUNT_CLOSED`) are persisted in `financial_transactions` (`FAILED`, 0 ledger entries) + `idempotency_keys` (`FAILED`, `422` response) and replayed deterministically on duplicate retries.
   - **Transient infrastructure failures** (DB outage, connection reset, `40P01` deadlock, `55P03` lock timeout, JVM crash) roll back completely without consuming the idempotency key, so subsequent retries execute normally.

---

## 7. Reversal & Reconciliation Strategy

### 7.1 Transaction Reversals
- Financial history is **never edited or deleted**. Corrections are exclusively performed via a new compensating `REVERSAL` transaction.
- **Binding Rules:**
  - Only `POSTED` non-reversal transactions can be reversed.
  - A transaction can be reversed **at most once** (enforced by partial unique index `uq_ft_single_active_reversal`).
  - Reversal entries must **exact-mirror** the original transaction's entries with opposite `DEBIT`/`CREDIT` directions (enforced by deferred PostgreSQL trigger).
  - **Insufficient Funds During Reversal (Binding Decision):** If the original recipient does not have sufficient funds to cover the reversal debit, the reversal **fails with HTTP `422 Unprocessable Entity` (`INSUFFICIENT_FUNDS`)**. **No administrative overdraft override is permitted in V1.**

### 7.2 Ledger & Balance Reconciliation
- Runs on a schedule (e.g., hourly) and on-demand by `ADMIN`/`AUDITOR`.
- Executes inside a **`REPEATABLE READ` `READ ONLY`** snapshot transaction so it observes a consistent point-in-time state across `accounts` and `ledger_entries` without blocking live transfers:
  1. **Per-Account Balance Check:**
     ```sql
     SELECT a.id, a.balance AS materialized_balance,
            COALESCE(SUM(
                CASE WHEN le.direction = a.normal_balance THEN le.amount ELSE -le.amount END
            ), 0) AS ledger_balance
     FROM accounts a
     LEFT JOIN ledger_entries le ON le.account_id = a.id
     GROUP BY a.id, a.balance
     HAVING a.balance <> COALESCE(SUM(
                CASE WHEN le.direction = a.normal_balance THEN le.amount ELSE -le.amount END
            ), 0);
     ```
  2. **Global Trial Balance Check (per currency):**
     ```sql
     SELECT currency_code,
            SUM(CASE WHEN direction = 'DEBIT'  THEN amount ELSE 0 END) AS total_debits,
            SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END) AS total_credits
     FROM ledger_entries
     GROUP BY currency_code
     HAVING SUM(CASE WHEN direction = 'DEBIT'  THEN amount ELSE 0 END)
         <> SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END);
     ```
- **Discrepancy Policy:** If any mismatch is found, the run is persisted with `status = 'MISMATCH_DETECTED'` and `discrepancy_details`, an `AUDIT_LOG` alert is emitted, and **no automatic balance overwrite occurs**. Financial discrepancies must be investigated by engineering/operations and resolved via an audited adjusting entry.

---

## 8. Critical Scenarios & Failure Behavior

| # | Scenario | System Behavior & Guarantees |
|---|---|---|
| 1 | **Two simultaneous transfers competing for the same balance** (e.g., balance = $100, two concurrent $80 transfers) | Both transactions run `SELECT ... FOR UPDATE` in deterministic UUID order. T1 acquires the lock, debits $80 (balance = $20), inserts balanced entries, and commits. T2 then acquires the lock, reads the freshly committed balance ($20), sees `$20 < $80`, commits a `FAILED` transaction (0 ledger entries) + idempotency record, and returns `422 INSUFFICIENT_FUNDS`. Double-spend is impossible. |
| 2 | **Duplicate transfer requests** (sequential or concurrent, same `Idempotency-Key` & payload) | PostgreSQL unique index `(scope_user_id, operation_type, idempotency_key)` serializes concurrent duplicates. Once T1 commits, T2 verifies `request_hash` matches and replays the exact cached `201 Created` (or `422`) response without executing a second transfer. |
| 3 | **Same idempotency key with different request content** | T2 detects `existing.request_hash != incoming.request_hash`, aborts without touching accounts or ledger, writes a `DENIED` audit log, and returns `409 Conflict` (`IDEMPOTENCY_KEY_CONFLICT`). |
| 4 | **Process crash (JVM kill / OOM) during transfer** | Before `COMMIT`: PostgreSQL detects the closed connection, automatically rolls back all uncommitted writes (accounts, transaction, ledger entries, idempotency key), and releases all locks. Client retry with the same `Idempotency-Key` executes cleanly. After `COMMIT` (before HTTP response reaches client): transfer is durably persisted; client retry with the same `Idempotency-Key` replays the saved `201 Created` response. |
| 5 | **Database transaction rollback** (constraint violation, lock timeout, or runtime exception) | Entire unit of work rolls back atomically—no partial debit without credit, no balance update without ledger entry, no orphaned `IN_PROGRESS` idempotency key. Transient lock/deadlock errors (`40P01`/`55P03`) are retried up to 3 times; terminal errors return `500`/`503` while preserving consistency. |
| 6 | **Attempted negative balance** (transfer exceeding balance or direct bug in Java code) | Application pre-check rejects with `422 INSUFFICIENT_FUNDS`. Even if bypassed by a code defect, PostgreSQL `CHECK (allow_negative_balance = TRUE OR balance >= 0)` rejects the `UPDATE` and rolls back the transaction. |
| 7 | **Unbalanced or invalid ledger entries** (code bug inserting only 1 entry, wrong accounts, or mismatched debit/credit amounts) | Direct inserts by `ledger_runtime` are blocked by privilege revocation; even inside a privileged context, PostgreSQL deferred constraint trigger `trg_ledger_entries_integrity` verifies transaction-specific account identities, directions, and amounts at `COMMIT` and rolls back the entire transaction on any violation. |
| 8 | **Unauthorized account access** (Customer A attempts to debit or read Customer B's account, or Customer attempts `ADMIN` funding/reversal) | Rejected by Spring Security role checks and explicit ownership checks (`account.userId == authenticatedUserId`) with `403 Forbidden` (including before any idempotency replay). An audit entry (`outcome = 'DENIED'`) is persisted in a separate post-transaction audit call after the primary transaction/request handler releases locks—never via nested `REQUIRES_NEW` under financial locks. |
| 9 | **Transaction reversal** | Admin initiates reversal with an `Idempotency-Key`. Original transaction is locked (`FOR UPDATE`), verified `POSTED` and not yet reversed, accounts locked in deterministic order, compensating `REVERSAL` transaction + opposite entries posted, original marked `REVERSED`. Partial unique index guarantees a second reversal attempt fails with `409 Conflict`. |
| 10 | **Disagreement between materialized balance and ledger history** | Reconciliation job (running in `REPEATABLE READ READ ONLY`) flags `MISMATCH_DETECTED` with exact account ID, materialized balance, computed ledger balance, and delta; emits critical audit alert; freezes automated remediation pending human investigation. |

---

## 9. Security Assumptions, Authorization Boundaries & Audit Logging (FIN-D05)

### 9.1 Authentication & Role-Based Access Control (RBAC)
- **Authentication (Binding Decision):** Stateless **JWT** authentication will be implemented in the dedicated security phase; passwords hashed with Argon2id/BCrypt.
- **Roles:**
  - `CUSTOMER`: Create/view own accounts (multiple accounts per customer and currency are allowed), view own ledger entries/transactions, initiate `TRANSFER` from own `ACTIVE` accounts.
  - `ADMIN`: Operational endpoints—`OPENING_FUNDING`, `SIMULATED_DEPOSIT`, `SIMULATED_WITHDRAWAL`, `REVERSAL` (no overdraft override), account `FREEZE`/`UNFREEZE`, trigger `reconciliation_runs`.
  - `AUDITOR`: Read-only access to `audit_logs`, `reconciliation_runs`, and ledger/transaction views; zero write permissions.

### 9.2 Audit Logging Architecture & Operational Risks
- **No Nested `REQUIRES_NEW` Under Row Locks:** Opening a nested `REQUIRES_NEW` transaction while a financial transaction holds `FOR UPDATE` locks is **prohibited**. Under concurrency with a HikariCP pool of size $P$, $P$ concurrent requests each holding 1 connection and requesting a 2nd for `REQUIRES_NEW` cause an immediate **connection pool exhaustion self-deadlock**.
- **Two-Mode Persistence Model:**
  1. **Successful Financial Postings & Persisted Deterministic Business Failures:** Audit rows are inserted **atomically inside the same database transaction** (inside the controlled posting function). This requires zero extra pool connections and guarantees 1-to-1 atomicity between committed financial outcomes and their audit records.
  2. **Denied Requests (`403`, `409` Idempotency Conflict) & Rolled-Back Transient Failures:** Audited via a **separate, post-transaction** database call executed *after* the primary transaction has rolled back and released its connection and row locks (in the outer non-transactional facade / security handler).
- **Foreign Key Visibility & Locking Risks:**
  - `audit_logs.entity_id` is intentionally **not** a foreign key to `financial_transactions` or `accounts`, preventing post-rollback audit inserts from failing on rolled-back entity IDs or taking lock contention on hot transaction rows.
  - `audit_logs.actor_user_id` references `users(id)` (`KEY SHARE` lock only on `users`, which is rarely updated and never updated during transfers).
- **Audit Persistence Failure Policy:**
  - For atomic in-transaction financial audits: an audit insert failure rolls back the financial transaction (fail-closed).
  - For post-transaction denied/failure audits: failure to persist emits a structured `CRITICAL_AUDIT_PERSISTENCE_FAILURE` log event to stdout/stderr (for SIEM/log shipping) and increments an operational alert metric without masking the original HTTP error returned to the caller.
- **Crash Windows & Durability Limitations:**
  - Between a primary transaction rollback (or security denial) and the post-transaction audit commit, a JVM crash can lose that denied-request database audit row (mitigated by structured application access logs).
  - **No Durability Guarantee During Total DB Outages:** FinLedger explicitly does **not** claim guaranteed database audit durability when PostgreSQL itself is unreachable; during total DB outages, application-level structured logs serve as best-effort fallback only.
- **Sensitive Data Redaction:** `password_hash`, JWTs, `Authorization` headers, and raw credentials are strictly excluded from `audit_logs.metadata`, exception messages, and `idempotency_keys.response_body`.

---

## 10. Required Adversarial Test Matrix

> **Mandatory Commit-Verification Rule:** All deferred integrity trigger tests **must** execute real PostgreSQL `COMMIT` boundaries (e.g., via `TransactionTemplate` with `Propagation.REQUIRES_NEW` / programmatic commit and explicit post-commit cleanup), **never** relying solely on ORM `flush()` or `@Transactional` Spring test methods that roll back at the end of the test. All integration tests **must** run against **PostgreSQL 17 via Testcontainers** (never H2).

| # | Category | Adversarial Test Case | Expected Enforcement & Verification |
|---|---|---|---|
| 1 | **Ledger Integrity (FIN-D02)** | Balanced (`DEBIT == CREDIT`) entries whose amounts do **not** match `financial_transactions.amount` | Deferred trigger rejects at real `COMMIT`; transaction rolls back completely. |
| 2 | **Ledger Integrity (FIN-D02)** | Balanced entries targeting **incorrect accounts** (mismatching `source_account_id`/`destination_account_id` or disallowed account categories) | Deferred trigger rejects at real `COMMIT`; transaction rolls back completely. |
| 3 | **Ledger Immutability (FIN-D01)** | Attempting to `INSERT` additional `ledger_entries` into an already finalized (`POSTED`, `REVERSED`, or `FAILED`) transaction | `trg_ledger_entries_insert_guard` raises `restrict_violation` immediately. |
| 4 | **Ledger Immutability (FIN-D01)** | Attempting to `COMMIT` a `financial_transactions` row left in `PENDING` state, or a `FAILED` transaction with attached `ledger_entries` | Deferred trigger rejects at real `COMMIT`; incomplete/invalid state cannot persist. |
| 5 | **Materialized Balance (FIN-D03)** | Attempting direct `UPDATE accounts SET balance = ...` or direct `INSERT INTO ledger_entries` using the `ledger_runtime` runtime role | PostgreSQL rejects with `permission denied` (`42501`). |
| 6 | **Ledger Immutability (FIN-D01)** | Attempting `UPDATE`, `DELETE`, and `TRUNCATE` on `ledger_entries` and `audit_logs` using the `ledger_runtime` runtime role (and verifying trigger enforcement under owner role) | Runtime role rejected with `permission denied`; trigger layer raises `restrict_violation` on `UPDATE`/`DELETE`/`TRUNCATE`. |
| 7 | **Concurrency & Reversal** | Concurrent duplicate `REVERSAL` requests targeting the same `POSTED` transaction | Exactly 1 reversal commits; 2nd fails with `409 Conflict` (`uq_ft_single_active_reversal`); original transaction reversed once. |
| 8 | **Reversal Policy** | Reversal attempted after original recipient has spent/withdrawn the funds | Reversal fails with `422 INSUFFICIENT_FUNDS`; no negative customer balance; no admin overdraft override. |
| 9 | **Idempotency (FIN-D04)** | Duplicate requests with the same `Idempotency-Key` and numerically equivalent amount representations (`"100"`, `"100.0"`, `"100.00"`) | Identical SHA-256 fingerprint; single posting; cached `201 Created` replayed (after verifying caller authorization). |
| 10 | **Idempotency (FIN-D04)** | Reuse of the same `Idempotency-Key` with different payload (different amount, account, or currency) | Rejected with `409 Conflict`; zero ledger mutations; post-TX `DENIED` audit log recorded. |
| 11 | **Idempotency & Recovery (FIN-D04)** | Transient failure (simulated DB exception / disconnect mid-transfer) followed by retry with the same `Idempotency-Key` | First attempt rolls back without consuming key; retry succeeds and commits cleanly. |
| 12 | **Deadlock Recovery** | Simulated PostgreSQL deadlock (`40P01`) / lock timeout (`55P03`) under concurrent load | Outer non-TX retry facade catches error and succeeds on retry using a **fresh** database transaction; zero aborted-transaction (`25P02`) errors. |
| 13 | **Monetary Precision (FIN-D06)** | Excess precision (`10.125 USD`, `0.001 TRY`), non-finite numeric (`NaN`, `Infinity`), and overflow (`1000000000000000.00`) tested at API **and** direct PostgreSQL function boundaries | Rejected at both API (`400`) and PostgreSQL function/storage boundaries; zero silent rounding or overflow. |
| 14 | **Audit & Pool Safety (FIN-D05)** | High concurrency burst saturating the HikariCP connection pool (e.g., pool size 4 with 20 concurrent transfers + denials) | Zero connection-pool self-deadlocks (no nested `REQUIRES_NEW` under locks); all committed transfers have atomic audit rows; denied requests audit post-TX. |
| 15 | **Reconciliation (FIN-D03)** | Deliberately corrupt `accounts.balance` using privileged test fixture (`ledger_migrator`), then execute `reconciliation_runs` | Reconciliation reports `status = 'MISMATCH_DETECTED'` with exact `{accountId, materializedBalance, ledgerBalance, delta}` and does **not** auto-overwrite the balance. |

---

## 11. Architecture Decision Records (ADRs)

### ADR-001: Controlled `SECURITY DEFINER` Posting Function + Materialized Balance vs. Direct ORM Balance Updates
- **Decision:** Keep a materialized `balance` on `accounts` updated atomically with `ledger_entries` exclusively through hardened `SECURITY DEFINER` PostgreSQL posting functions (`SET search_path = pg_catalog, ledger, pg_temp`), revoking direct `accounts.balance` `UPDATE` and `ledger_entries` `INSERT` from `ledger_runtime`.
- **Alternatives Considered:** Updating `accounts.balance` directly via JPA/Hibernate from the runtime role, or computing balance via dynamic `SUM(ledger_entries)`.
- **Rationale:** Direct ORM updates allow buggy endpoints or raw queries to drift `accounts.balance` from `ledger_entries`. Dynamic `SUM` prevents row-level `CHECK (balance >= 0)` enforcement and degrades with ledger volume. Controlled posting functions enforce atomic coupling at the database privilege boundary, with `reconciliation_runs` acting strictly as an independent detective verification layer.
- **Tradeoff:** Moves core posting SQL into versioned Flyway-managed PL/pgSQL functions (must be thoroughly tested via Testcontainers).

### ADR-002: Pessimistic Row Locking (`FOR UPDATE`) in Deterministic Order vs. Optimistic Locking
- **Decision:** Use `READ COMMITTED` + `SELECT ... FOR UPDATE` ordered by `account_id ASC` inside the posting function for all financial balance mutations.
- **Alternatives Considered:** JPA `@Version` optimistic locking with retries, or `SERIALIZABLE` isolation.
- **Rationale:** Under hot-account contention (e.g., `SYS-RESERVE-USD`), optimistic locking causes retry storms. Deterministic `FOR UPDATE` serializes cleanly without deadlocks and bounds latency.
- **Tradeoff:** Holds row locks for the duration of the DB transaction; no external I/O or nested transactions are permitted inside `@Transactional`.

### ADR-003: Single-Transaction `INSERT ... ON CONFLICT DO NOTHING` Idempotency (Indefinite V1 Retention)
- **Decision:** Claim `idempotency_keys` inside the main financial transaction using `INSERT ... ON CONFLICT DO NOTHING RETURNING id`, hash normalized validated domain fields, verify authorization before replay, and retain financial idempotency records indefinitely in V1.
- **Alternatives Considered:** Separate-transaction `IN_PROGRESS` reservation, raw JSON hashing, or 24-hour TTL auto-deletion.
- **Rationale:** Avoids stuck `IN_PROGRESS` locks on JVM crashes, prevents PostgreSQL aborted-transaction (`25P02`) states on unique violations, handles equivalent numeric formats (`100` vs `100.00`), and preserves permanent replay/audit history in V1.
- **Tradeoff:** Unbounded long-term growth of `idempotency_keys` (to be addressed via partitioning/archival in a future version if needed).

### ADR-004: Transaction-Specific Deferred Constraint Triggers at `COMMIT`
- **Decision:** Enforce exact entry count, account identities, directions, amounts, currencies, reversal mirroring, and no committed `PENDING` rows via `DEFERRABLE INITIALLY DEFERRED` triggers at `COMMIT`.
- **Alternatives Considered:** Naive `SUM(DEBIT) == SUM(CREDIT)` check or application-only validation.
- **Rationale:** A naive balance sum allows balanced-but-wrong postings (wrong accounts or wrong amounts). Binding `source_account_id`/`destination_account_id` on `financial_transactions` lets PostgreSQL enforce full accounting correctness at commit time.
- **Tradeoff:** Minor per-commit trigger overhead (indexed on `transaction_id`).

### ADR-005: `NUMERIC(19, 2)` Storage + Unconstrained `NUMERIC` Function Input for V1 (`TRY`, `USD`, `EUR`)
- **Decision:** Store monetary values as `NUMERIC(19, 2)` with explicit finite (`<> 'NaN'`, `<> 'Infinity'`) and range checks, while accepting unconstrained `NUMERIC` in posting functions to detect and reject excess precision (`p_amount <> TRUNC(p_amount, 2)`) before PostgreSQL can silently round.
- **Alternatives Considered:** `NUMERIC(19, 4)` or `BIGINT` minor units (cents).
- **Rationale:** V1 exclusively supports 2-decimal currencies (`TRY`, `USD`, `EUR`). Using `NUMERIC(19, 2)` aligns storage with domain rules while the unconstrained function parameter prevents PostgreSQL's silent scale coercion.
- **Tradeoff:** Future support for 3-decimal currencies (e.g., `KWD`) or fractional fee rates would require a schema migration to widen scale.
