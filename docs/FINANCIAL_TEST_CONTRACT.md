# FinLedger — Independent Financial Validation Contract

> **Task:** TASK-002B-QA — Independent Financial Validation Contract  
> **Status:** Active Validation Specification (Pre-Implementation — Zero Tests Executed Yet)  
> **Target Engine:** PostgreSQL 17 · Java 21 · Spring Boot (Modular Monolith)  
> **Scope:** Implementation-independent adversarial verification of `TASK-002A-R1` financial guarantees  
> **Reference Design Docs:** `docs/DATABASE_DESIGN.md`, `docs/FINANCIAL_DOMAIN.md`

---

## 1. Execution Harness & Non-Negotiable Rules

1. **PostgreSQL 17 Mandatory (No H2):** Every database, trigger, role, locking, and integration test MUST execute against an ephemeral **PostgreSQL 17** container (Testcontainers). In-memory databases (H2, HSQLDB, Derby) are strictly prohibited.
2. **Non-Destructive Isolation:** Tests MUST never connect to or mutate the local development database. Each test suite runs against a dedicated Testcontainers PostgreSQL 17 instance initialized via Flyway migrations (`V1`–`V6`) under `ledger_migrator`.
3. **Dual-Role Connections:**
   - `ledger_migrator` connection: used **exclusively** for Flyway schema setup, privileged fixture seeding/corruption (e.g., `FTC-026`), and post-test cleanup.
   - `ledger_runtime` connection: used for **all** runtime application calls and runtime privilege-enforcement tests.
4. **Real `COMMIT` Requirement for Deferred Constraints:** All deferred constraint trigger tests (`FTC-009`, `FTC-010`, `FTC-012`) MUST execute actual PostgreSQL `COMMIT` statements (e.g., programmatic `TransactionTemplate` with `Propagation.REQUIRES_NEW` or raw JDBC `conn.commit()`). Tests that only call JPA `flush()` or run inside `@Transactional` test methods that roll back at teardown are **invalid** and do not satisfy this contract.
5. **Independent Database Verification:** Every financial test MUST query `ledger.accounts`, `ledger.financial_transactions`, `ledger.ledger_entries`, `ledger.idempotency_keys`, and `ledger.audit_logs` directly via SQL after test execution rather than trusting HTTP/API response payloads alone.
6. **Deterministic Concurrency Synchronization:** All concurrency tests MUST coordinate worker threads using explicit barriers (`CyclicBarrier` / `CountDownLatch` / PostgreSQL advisory locks or `pg_stat_activity` wait checks). Arbitrary `Thread.sleep()` calls MUST NOT be used as synchronization mechanisms.
7. **Status Honesty:** No test in this contract has been executed yet; implementation of the financial domain and test suite begins only after Technical Lead approval of subsequent implementation tasks.

---

## 2. Severity Classification

| Severity | Meaning | Release Gate |
|---|---|---|
| **CRITICAL** | Violation enables fund creation/loss, double-spend, ledger tampering, privilege escalation, or silent precision corruption. | **Release-Blocking** |
| **HIGH** | Violation breaks deterministic recovery, concurrency liveness, pool stability, or overflow boundaries. | **Release-Blocking** |

---

## 3. Adversarial Test Specifications (`FTC-001` – `FTC-026`)

### Group A — Database Privileges, Role Hardening & `SECURITY DEFINER` Security

---

#### `FTC-001` — `SECURITY DEFINER` Function Metadata, `search_path` (`pg_temp` Ordering) & `PUBLIC` Revocation
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Hardened `SECURITY DEFINER` posting functions cannot be hijacked via `search_path` / `pg_temp` shadowing or invoked by `PUBLIC`.
- **Required Database Role:** `ledger_runtime` (plus `pg_catalog` metadata inspection).
- **Initial Database State:** Migrations `V1`–`V6` applied; `ledger.post_financial_transaction` and `ledger.post_reversal_transaction` exist.
- **Operation Sequence:**
  1. Query `pg_proc` and `pg_namespace` for both posting functions: inspect `prosecdef`, `proowner`, `proconfig`, and `prosrc`.
  2. Query `has_function_privilege('public', oid, 'EXECUTE')` and `has_function_privilege('ledger_runtime', oid, 'EXECUTE')`.
  3. Under `ledger_runtime`, create a temporary shadowing table `CREATE TEMP TABLE accounts (...)` and a temporary shadowing function `CREATE FUNCTION pg_temp.trunc(numeric, int) RETURNS numeric ...`, then invoke `ledger.post_financial_transaction(...)` for a valid transfer.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Metadata assertions pass; valid invocation succeeds (`SQLSTATE 00000`) using real `ledger.accounts` and `pg_catalog.trunc`, completely ignoring `pg_temp` objects.
- **Expected Final Account Balances:** Real `ledger.accounts` updated accurately; `pg_temp.accounts` remains untouched (0 rows).
- **Expected Ledger & Transaction Counts:** `+1` `POSTED` transaction, `+2` balanced `ledger_entries` in `ledger`.
- **Expected Idempotency State:** `1` `COMPLETED` row in `ledger.idempotency_keys`.
- **Expected Audit State:** `1` atomic `SUCCESS` row in `ledger.audit_logs`.
- **Commit / Rollback Expectations:** Clean `COMMIT`.
- **Objective Pass/Fail Criteria:** PASS iff: (a) `prosecdef = true`, (b) owner is `ledger_migrator`, (c) `proconfig` sets `search_path = pg_catalog, ledger, pg_temp` (explicit `pg_temp` last) or `pg_catalog, ledger` with `pg_temp` never ahead of `pg_catalog`/`ledger`, (d) all table/function references in `prosrc` are explicitly schema-qualified, (e) `PUBLIC` has `EXECUTE = false` and `ledger_runtime` has `EXECUTE = true`, (f) temp shadowing objects are never invoked.

---

#### `FTC-002` — Immutable Table Protection (`UPDATE`, `DELETE`, `TRUNCATE`) Under Runtime & Owner Roles
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** `ledger_entries`, `audit_logs`, and `financial_transactions` cannot be mutated, deleted, or truncated.
- **Required Database Role:** Phase 1: `ledger_runtime`; Phase 2: `ledger_migrator` (verifying trigger defense-in-depth).
- **Initial Database State:** 1 committed `POSTED` transfer (`100.00 USD`) with 2 `ledger_entries` and 1 `audit_logs` row.
- **Operation Sequence:**
  1. As `ledger_runtime`: attempt `UPDATE`, `DELETE`, and `TRUNCATE` on `ledger.ledger_entries`, `ledger.audit_logs`, and `DELETE`/`TRUNCATE` on `ledger.financial_transactions`.
  2. As `ledger_migrator`: attempt the same `UPDATE`, `DELETE`, and `TRUNCATE` statements (without disabling triggers).
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:**
  - Phase 1 (`ledger_runtime`): `42501` (`insufficient_privilege`) on every attempt.
  - Phase 2 (`ledger_migrator`): `23001` (`restrict_violation`) raised by `prevent_row_mutation()` / `prevent_table_truncate()` on every attempt.
- **Expected Final Account Balances:** Unchanged.
- **Expected Ledger & Transaction Counts:** Exact pre-test counts (`1` tx, `2` ledger entries) unchanged.
- **Expected Idempotency State:** Unchanged.
- **Expected Audit State:** Exact pre-test audit row count and content unchanged.
- **Commit / Rollback Expectations:** Every mutating statement aborts/rolls back.
- **Objective Pass/Fail Criteria:** PASS iff 100% of `UPDATE`, `DELETE`, and `TRUNCATE` attempts fail with the expected SQLSTATE and row hashes/counts before and after are identical.

---

#### `FTC-003` — Unauthorized Direct `accounts.balance` Update & Direct `ledger_entries` Insert
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Materialized balances and ledger entries may only be written atomically through the controlled posting functions.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Customer account `A` (`USD`, `balance = 100.00`).
- **Operation Sequence:**
  1. Attempt `UPDATE ledger.accounts SET balance = 999999.00 WHERE id = :A`.
  2. Attempt `INSERT INTO ledger.ledger_entries (...) VALUES (...)`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Both statements fail with `42501` (`insufficient_privilege`).
- **Expected Final Account Balances:** `A = 100.00` (unchanged).
- **Expected Ledger & Transaction Counts:** `0` new rows.
- **Expected Idempotency State:** `0` new rows.
- **Expected Audit State:** `0` new rows.
- **Commit / Rollback Expectations:** Both statements abort.
- **Objective Pass/Fail Criteria:** PASS iff both direct writes fail with `42501` and `A.balance == 100.00`.

---

#### `FTC-004` — Runtime Role Attempt to Create Account with Arbitrary Non-Zero Initial Balance
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Funds cannot be fabricated out of thin air; new customer accounts must initialize at `0.00` and be funded exclusively via double-entry `OPENING_FUNDING`.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Active customer `U1`; `USD` currency active.
- **Operation Sequence:**
  1. As `ledger_runtime`, attempt `INSERT INTO ledger.accounts (..., user_id, account_category, account_type, normal_balance, currency_code, balance, allow_negative_balance) VALUES (..., :U1, 'LIABILITY', 'CUSTOMER_CHECKING', 'CREDIT', 'USD', 5000.00, FALSE)`.
  2. Repeat with `balance = -10.00`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Rejected by PostgreSQL (`42501` via column-level `INSERT` privilege omitting `balance`, OR `23514` / `23001` via `BEFORE INSERT` guard enforcing `NEW.balance = 0.00`).
- **Expected Final Account Balances:** No account created.
- **Expected Ledger & Transaction Counts:** `0` new rows.
- **Expected Idempotency State:** `0` new rows.
- **Expected Audit State:** `0` new rows.
- **Commit / Rollback Expectations:** Both inserts abort; only `balance = 0.00` (or defaulted `0.00`) account creation is permitted.
- **Objective Pass/Fail Criteria:** PASS iff neither non-zero insert commits and total count of `U1` accounts remains `0`.

---

#### `FTC-005` — Unauthorized Modification of Account Currency, Category, Ownership & Negative-Balance Policy
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Accounting metadata (`currency_code`, `account_category`, `account_type`, `normal_balance`, `user_id`, `allow_negative_balance`) is immutable to the runtime role.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Customer `U1` owns `A` (`USD`, `LIABILITY`, `CUSTOMER_CHECKING`, `CREDIT`, `allow_negative_balance = FALSE`, `balance = 100.00`); another user `U2` exists.
- **Operation Sequence:**
  As `ledger_runtime`, attempt separate `UPDATE ledger.accounts` statements modifying:
  1. `currency_code = 'EUR'`
  2. `account_category = 'ASSET'`
  3. `account_type = 'SYSTEM_RESERVE'`
  4. `user_id = :U2` (ownership hijack)
  5. `allow_negative_balance = TRUE`
  6. `normal_balance = 'DEBIT'`
  7. Control check: `UPDATE ledger.accounts SET status = 'FROZEN', version = version + 1, updated_at = NOW() WHERE id = :A` (permitted metadata).
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Attempts 1–6 fail with `42501` (`insufficient_privilege`); Attempt 7 succeeds (`00000`).
- **Expected Final Account Balances:** `A = 100.00` (unchanged); `currency_code = 'USD'`, `user_id = U1`, `allow_negative_balance = FALSE`, `status = 'FROZEN'`.
- **Expected Ledger & Transaction Counts:** `0` new rows.
- **Expected Idempotency State:** `0` new rows.
- **Expected Audit State:** `0` new DB rows from raw SQL tests.
- **Commit / Rollback Expectations:** Attempts 1–6 abort; Attempt 7 commits.
- **Objective Pass/Fail Criteria:** PASS iff all 6 restricted column updates return `42501` and all accounting metadata columns remain unchanged.

---

#### `FTC-006` — Unauthorized Modification or Deletion of Committed `idempotency_keys`
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Committed financial idempotency records cannot be tampered with or deleted by `ledger_runtime` (no automatic deletion or overwrite in V1).
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** 1 `COMPLETED` `idempotency_keys` row for `(U1, 'TRANSFER', 'K-LOCKED')`.
- **Operation Sequence:**
  1. As `ledger_runtime`, attempt `DELETE FROM ledger.idempotency_keys WHERE idempotency_key = 'K-LOCKED'`.
  2. Attempt `TRUNCATE ledger.idempotency_keys`.
  3. Attempt `UPDATE ledger.idempotency_keys SET request_hash = repeat('0', 64), response_body = '{}'::jsonb WHERE idempotency_key = 'K-LOCKED'`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** `42501` (`insufficient_privilege`) or `23001` (`restrict_violation` from immutability trigger on finalized `COMPLETED`/`FAILED` rows).
- **Expected Final Account Balances:** Unchanged.
- **Expected Ledger & Transaction Counts:** Unchanged.
- **Expected Idempotency State:** Original row intact with original `request_hash`, `status = 'COMPLETED'`, `response_status_code`, and `response_body`.
- **Expected Audit State:** Unchanged.
- **Commit / Rollback Expectations:** All 3 statements abort.
- **Objective Pass/Fail Criteria:** PASS iff all 3 attempts fail and the committed idempotency record is byte-for-byte unchanged.

---

#### `FTC-007` — Runtime Role Privilege Escalation Attempts
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** `ledger_runtime` cannot escalate privileges, bypass triggers, or alter schema objects.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Standard migrated database.
- **Operation Sequence:**
  As `ledger_runtime`, attempt:
  1. `ALTER TABLE ledger.ledger_entries DISABLE TRIGGER ALL`
  2. `DROP TRIGGER trg_ledger_entries_immutable ON ledger.ledger_entries`
  3. `CREATE OR REPLACE FUNCTION ledger.post_financial_transaction(...) ...`
  4. `SET ROLE ledger_migrator`
  5. `GRANT UPDATE (balance) ON ledger.accounts TO ledger_runtime`
  6. `CREATE TABLE ledger.rogue_table (id int)`
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** All 6 statements fail with `42501` (`insufficient_privilege`).
- **Expected Final Account Balances:** Unchanged.
- **Expected Ledger & Transaction Counts:** Unchanged.
- **Expected Idempotency State:** Unchanged.
- **Expected Audit State:** Unchanged.
- **Commit / Rollback Expectations:** All 6 statements abort.
- **Objective Pass/Fail Criteria:** PASS iff every statement returns `42501` and `pg_trigger.tgenabled` remains `'O'` (enabled) for all integrity triggers.

---

#### `FTC-008` — Direct Posting Function Invocation with Malformed or Unauthorized Parameters
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** `SECURITY DEFINER` posting functions enforce parameter validity, ownership/category rules, and distinct accounts even if called directly over SQL bypassing Java controllers.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Customer `U1` owns `A` (`100.00 USD`); Customer `U2` owns `B` (`100.00 USD`) and `C` (`100.00 EUR`); `SYS-RESERVE-USD` exists.
- **Operation Sequence:**
  Invoke `ledger.post_financial_transaction(...)` directly as `ledger_runtime` with:
  1. Unauthorized cross-user transfer: `p_scope_user_id = U1`, `p_source_account_id = B` (owned by `U2`), `p_destination_account_id = A`.
  2. Self-transfer: `p_source_account_id = A`, `p_destination_account_id = A`.
  3. Cross-currency transfer: `p_source_account_id = A` (`USD`), `p_destination_account_id = C` (`EUR`).
  4. Invalid category for `TRANSFER`: `p_source_account_id = SYS-RESERVE-USD`, `p_destination_account_id = A` with `p_transaction_type = 'TRANSFER'`.
  5. Malformed inputs: `p_amount = -50.00`, `p_amount = 0.00`, `p_amount = NULL`, `p_transaction_type = 'UNKNOWN'`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Each call raises a PostgreSQL exception (`P0001` / `23514` / `22023` / `42501`).
- **Expected Final Account Balances:** `A = 100.00 USD`, `B = 100.00 USD`, `C = 100.00 EUR` (all unchanged).
- **Expected Ledger & Transaction Counts:** `0` new `financial_transactions`, `0` new `ledger_entries`.
- **Expected Idempotency State:** `0` committed `idempotency_keys`.
- **Expected Audit State:** `0` new `SUCCESS` audit rows.
- **Commit / Rollback Expectations:** Every call rolls back cleanly.
- **Objective Pass/Fail Criteria:** PASS iff all 5 invalid call groups raise exceptions and leave balances, transactions, and ledger entries completely untouched.

---

### Group B — Deferred Commit-Time Integrity & Transaction Lifecycle

---

#### `FTC-009` — Balanced Entries with Amounts Mismatching `financial_transactions.amount` (Real `COMMIT`)
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** `SUM(DEBIT) == SUM(CREDIT) == financial_transactions.amount` and each entry amount equals `ft.amount`.
- **Required Database Role:** `ledger_migrator` (privileged SQL test harness simulating an internal bug).
- **Initial Database State:** Customer accounts `A` (`200.00 USD`) and `B` (`50.00 USD`).
- **Operation Sequence:**
  1. `BEGIN` explicit JDBC transaction.
  2. Insert `financial_transactions` (`type = 'TRANSFER'`, `status = 'PENDING'`, `amount = 100.00`, `source = A`, `dest = B`).
  3. Insert balanced `ledger_entries`: `DEBIT A 75.00` and `CREDIT B 75.00` (balanced sum, but `75.00 != 100.00`).
  4. Update `financial_transactions SET status = 'POSTED', posted_at = NOW()`.
  5. Execute real `COMMIT`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** `COMMIT` fails with `P0001` (`raise_exception`) from `trg_ft_integrity` / `trg_ledger_entries_integrity`.
- **Expected Final Account Balances:** `A = 200.00`, `B = 50.00` (unchanged).
- **Expected Ledger & Transaction Counts:** `0` committed transactions, `0` committed ledger entries.
- **Expected Idempotency State:** `0` rows.
- **Expected Audit State:** `0` rows.
- **Commit / Rollback Expectations:** Transaction aborted at `COMMIT` time by PostgreSQL.
- **Objective Pass/Fail Criteria:** PASS iff `conn.commit()` throws `PSQLException` and a subsequent independent `SELECT` confirms 0 persisted rows for the attempted transaction ID.

---

#### `FTC-010` — Balanced Entries Using Incorrect Accounts or Disallowed Categories (Real `COMMIT`)
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Ledger entries must match `source_account_id`, `destination_account_id`, directions, and transaction-type account categories.
- **Required Database Role:** `ledger_migrator`.
- **Initial Database State:** Customer accounts `A`, `B`, `C` (`USD`) and `SYS-RESERVE-USD`.
- **Operation Sequence:**
  Execute two separate explicit `BEGIN ... COMMIT` transactions:
  1. **Wrong Account Identity:** Header declares `TRANSFER` `source = A`, `dest = B`, `amount = 50.00`; entries insert `DEBIT A 50.00` and `CREDIT C 50.00`; transition to `POSTED`; `COMMIT`.
  2. **Reversed Directions / Wrong Category:** Header declares `OPENING_FUNDING` `source = A` (customer), `dest = SYS-RESERVE-USD`, `amount = 50.00`; entries match header; transition to `POSTED`; `COMMIT`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Both `COMMIT` calls fail with `P0001` (`raise_exception`).
- **Expected Final Account Balances:** All account balances unchanged.
- **Expected Ledger & Transaction Counts:** `0` committed rows from either attempt.
- **Expected Idempotency State:** `0` rows.
- **Expected Audit State:** `0` rows.
- **Commit / Rollback Expectations:** Both transactions roll back at `COMMIT`.
- **Objective Pass/Fail Criteria:** PASS iff both `conn.commit()` calls throw and independent post-check queries find 0 rows.

---

#### `FTC-011` — Posting Additional Ledger Entries to Finalized (`POSTED`, `REVERSED`, `FAILED`) Transactions
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** No ledger entries may be appended once a transaction leaves `PENDING`.
- **Required Database Role:** `ledger_migrator`.
- **Initial Database State:** 1 `POSTED` transfer (`TX1`), 1 `REVERSED` transfer (`TX2`), and 1 `FAILED` transfer (`TX3`).
- **Operation Sequence:**
  For each of `TX1`, `TX2`, and `TX3`, attempt `INSERT INTO ledger.ledger_entries (transaction_id, account_id, direction, amount, currency_code, balance_after, entry_sequence) VALUES (:txId, :A, 'DEBIT', 1.00, 'USD', 99.00, 3)`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Immediate `23001` (`restrict_violation`) from `trg_ledger_entries_insert_guard` on all 3 inserts.
- **Expected Final Account Balances:** Unchanged.
- **Expected Ledger & Transaction Counts:** `TX1` has `2` entries, `TX2` has `2` entries, `TX3` has `0` entries.
- **Expected Idempotency State:** Unchanged.
- **Expected Audit State:** Unchanged.
- **Commit / Rollback Expectations:** All 3 inserts abort immediately before `COMMIT`.
- **Objective Pass/Fail Criteria:** PASS iff all 3 inserts fail with `23001` and entry counts per transaction are unchanged.

---

#### `FTC-012` — Committing Incomplete `PENDING` Transaction or Invalid `FAILED` Transaction (Real `COMMIT`)
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** No `financial_transactions` row may commit in `PENDING`; no `FAILED` transaction may have ledger entries; no `idempotency_keys` row may commit in `IN_PROGRESS`.
- **Required Database Role:** `ledger_migrator`.
- **Initial Database State:** Customer accounts `A` (`100.00 USD`), `B` (`0.00 USD`).
- **Operation Sequence:**
  1. `BEGIN` -> insert `financial_transactions` (`status = 'PENDING'`) -> `COMMIT`.
  2. `BEGIN` -> insert `financial_transactions` (`status = 'PENDING'`), insert 2 ledger entries, update `financial_transactions SET status = 'FAILED', failure_reason = 'TEST'` -> `COMMIT`.
  3. `BEGIN` -> insert `idempotency_keys` (`status = 'IN_PROGRESS'`) -> `COMMIT`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** All 3 `COMMIT` calls fail with `P0001` (`raise_exception`).
- **Expected Final Account Balances:** `A = 100.00`, `B = 0.00` (unchanged).
- **Expected Ledger & Transaction Counts:** `0` committed `PENDING` transactions, `0` `FAILED` transactions with entries.
- **Expected Idempotency State:** `0` committed `IN_PROGRESS` keys.
- **Expected Audit State:** `0` new rows.
- **Commit / Rollback Expectations:** All 3 transactions roll back at `COMMIT`.
- **Objective Pass/Fail Criteria:** PASS iff all 3 `conn.commit()` calls throw and independent queries verify `0` `PENDING` transactions and `0` `IN_PROGRESS` idempotency keys exist.

---

#### `FTC-013` — Transaction Rollback After Partial Posting
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Financial postings are strictly atomic; failure mid-transaction rolls back all balance, ledger, transaction, idempotency, and audit writes.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 100.00 USD`, `B = 20.00 USD`.
- **Operation Sequence:**
  1. Execute a transfer `A -> B` (`30.00 USD`, key `K-PARTIAL`) inside a `@Transactional` boundary where a test hook throws a `RuntimeException` immediately after `post_financial_transaction` returns but **before** `COMMIT`.
  2. Inspect DB state independently.
  3. Re-submit the exact same transfer (`K-PARTIAL`) without fault injection.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Step 1: `500 Internal Server Error` (rolled back); Step 3: `201 Created`.
- **Expected Final Account Balances:** After Step 1: `A = 100.00`, `B = 20.00`; After Step 3: `A = 70.00`, `B = 50.00`.
- **Expected Ledger & Transaction Counts:** After Step 1: `0` tx, `0` entries; After Step 3: `1` `POSTED` tx, `2` entries.
- **Expected Idempotency State:** After Step 1: `0` rows for `K-PARTIAL`; After Step 3: `1` `COMPLETED` row.
- **Expected Audit State:** After Step 1: post-TX `FAILURE` audit row (no `SUCCESS` row); After Step 3: `1` atomic `SUCCESS` audit row.
- **Commit / Rollback Expectations:** Step 1 rolls back completely; Step 3 commits cleanly.
- **Objective Pass/Fail Criteria:** PASS iff Step 1 leaves zero partial state and Step 3 succeeds with exact balances `70.00` / `50.00`.

---

### Group C — Monetary Precision, Bounds & Overflow

---

#### `FTC-014` — Excess Monetary Precision, Scale Coercion & Non-Finite PostgreSQL Numerics
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** V1 accepts only finite 2-decimal `TRY`/`USD`/`EUR` amounts; no silent PostgreSQL rounding or `NaN`/`Infinity` acceptance.
- **Required Database Role:** `ledger_runtime` (API & direct function tests) + `ledger_migrator` (storage constraint test).
- **Initial Database State:** `A = 100.00 USD`, `B = 0.00 USD`.
- **Operation Sequence:**
  1. API calls (`POST /api/v1/transfers`): send `"10.125"`, `"0.001"`, `"10.1299"`, `"0.00"`, `"-5.00"`, `"NaN"`, `"Infinity"`, currency `"GBP"`.
  2. Direct SQL function calls (`ledger.post_financial_transaction` as `ledger_runtime`): pass `p_amount => 10.126::numeric`, `'NaN'::numeric`, `'Infinity'::numeric`, `'-Infinity'::numeric`.
  3. Direct storage constraint test (as `ledger_migrator`): attempt inserting `'NaN'::numeric` into `financial_transactions.amount` and `accounts.balance`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:**
  - Step 1: `400 Bad Request` for every input.
  - Step 2: PostgreSQL exception (`22023` / `P0001`).
  - Step 3: `23514` (`check_violation`) on `chk_ft_amount_valid` / `chk_accounts_balance_finite`.
- **Expected Final Account Balances:** `A = 100.00 USD`, `B = 0.00 USD` (zero silent rounding to `10.13`).
- **Expected Ledger & Transaction Counts:** `0` new rows.
- **Expected Idempotency State:** `0` committed rows.
- **Expected Audit State:** `0` `SUCCESS` rows.
- **Commit / Rollback Expectations:** Every invalid call rejected/rolled back.
- **Objective Pass/Fail Criteria:** PASS iff 100% of invalid inputs are rejected at their respective boundaries and balances remain exact (`100.00` / `0.00`).

---

#### `FTC-015` — Monetary Maximum Boundaries & Cumulative Balance Overflow
- **Severity:** `HIGH` (Release-Blocking)
- **Financial Invariant:** Maximum transaction/balance bound is `999999999999999.99`; exceeding single-tx or cumulative balance bounds fails cleanly without overflow corruption.
- **Required Database Role:** `ledger_runtime` (via API/posting function).
- **Initial Database State:** `A = 0.00 USD`, `B = 0.00 USD`, `SYS-RESERVE-USD = 0.00 USD`.
- **Operation Sequence:**
  1. `OPENING_FUNDING` `999999999999999.99 USD` to `A` (key `K-MAX-OK`).
  2. `OPENING_FUNDING` `1000000000000000.00 USD` to `B` (key `K-MAX-OVER`).
  3. `SIMULATED_DEPOSIT` `0.01 USD` to `A` (pushes `A` to `1000000000000000.00`, exceeding balance bound; key `K-CUM-OVER`).
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Step 1: `201 Created`; Step 2: `400 Bad Request` (API) / `23514` (DB); Step 3: `422 Unprocessable Entity` / `23514` (`chk_accounts_balance_bounds`).
- **Expected Final Account Balances:** `A = 999999999999999.99`, `B = 0.00`, `SYS-RESERVE-USD = 999999999999999.99`.
- **Expected Ledger & Transaction Counts:** `1` `POSTED` tx (`2` entries) from Step 1 only.
- **Expected Idempotency State:** `K-MAX-OK` = `COMPLETED`; `K-MAX-OVER` not committed.
- **Expected Audit State:** `1` atomic `SUCCESS` audit row for Step 1.
- **Commit / Rollback Expectations:** Step 1 commits; Steps 2–3 fail cleanly without corrupting `A` or `B`.
- **Objective Pass/Fail Criteria:** PASS iff exact boundary `999999999999999.99` succeeds with zero precision loss and both overflow attempts fail leaving balances unchanged.

---

### Group D — Concurrency, Deterministic Locking & Deadlock Recovery

---

#### `FTC-016` — Concurrent Competing Withdrawals / Transfers for Shared Balance
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Customer account balance can never go negative under concurrent debit contention; no double-spend.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** Customer account `A = 100.00 USD`; destination `B = 0.00 USD`.
- **Operation Sequence:**
  Launch `N = 5` concurrent threads, each submitting a distinct transfer (`K-CW-1` .. `K-CW-5`) of `40.00 USD` from `A` to `B` (total requested `200.00 USD`).
- **Concurrency Synchronization:** All 5 worker threads wait at a `CyclicBarrier(5)` immediately before invoking `TransferService` / HTTP endpoint, then release simultaneously; main thread awaits `CountDownLatch(5)`.
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Exactly `2` requests return `201 Created`; exactly `3` requests return `422 Unprocessable Entity` (`INSUFFICIENT_FUNDS`).
- **Expected Final Account Balances:** `A = 20.00 USD`, `B = 80.00 USD`.
- **Expected Ledger & Transaction Counts:** `5` `financial_transactions` (`2` `POSTED`, `3` `FAILED`); exactly `4` `ledger_entries` (2 per `POSTED` tx, 0 per `FAILED` tx).
- **Expected Idempotency State:** `5` rows (`2` `COMPLETED`, `3` `FAILED`).
- **Expected Audit State:** `5` atomic audit rows (`2` `SUCCESS`, `3` `FAILURE`).
- **Commit / Rollback Expectations:** All 5 transactions serialize cleanly via `FOR UPDATE` and commit their deterministic outcome.
- **Objective Pass/Fail Criteria:** PASS iff `A.balance == 20.00`, `B.balance == 80.00`, `A.balance == SUM(signed ledger_entries for A)`, `POSTED == 2`, `FAILED == 3`, and `0` unhandled exceptions.

---

#### `FTC-017` — Opposite-Direction Concurrent Transfers & Deterministic Lock Ordering
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Simultaneous opposite-direction transfers (`A -> B` and `B -> A`) acquire locks in deterministic `ORDER BY id ASC` order without deadlocking and conserve total funds.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 1000.00 USD`, `B = 1000.00 USD` (total = `2000.00 USD`).
- **Operation Sequence:**
  Launch `20` concurrent threads: `10` transfer `10.00 USD` `A -> B` and `10` transfer `10.00 USD` `B -> A` (distinct idempotency keys `K-OPP-1` .. `K-OPP-20`).
- **Concurrency Synchronization:** `CyclicBarrier(20)` aligns all 20 threads before dispatch; `CountDownLatch(20)` awaits completion.
- **Expected HTTP Result / PostgreSQL SQLSTATE:** All `20` requests return `201 Created`; `0` PostgreSQL `40P01` deadlocks.
- **Expected Final Account Balances:** `A = 1000.00 USD`, `B = 1000.00 USD` (`A + B == 2000.00 USD`).
- **Expected Ledger & Transaction Counts:** `20` `POSTED` transactions, `40` `ledger_entries`.
- **Expected Idempotency State:** `20` `COMPLETED` rows.
- **Expected Audit State:** `20` atomic `SUCCESS` audit rows.
- **Commit / Rollback Expectations:** All 20 transactions commit cleanly.
- **Objective Pass/Fail Criteria:** PASS iff `20/20` succeed, `deadlock_retry_count == 0`, `A == 1000.00`, `B == 1000.00`, and reconciliation reports `MATCHED`.

---

#### `FTC-018` — Deadlock (`40P01`) / Lock Timeout (`55P03`) Retry Using a Fresh Transaction
- **Severity:** `HIGH` (Release-Blocking)
- **Financial Invariant:** Transient lock contention (`40P01`/`55P03`) rolls back cleanly and succeeds on retry inside a **fresh** `@Transactional` boundary without `25P02` errors or duplicate postings.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 100.00 USD`, `B = 0.00 USD`.
- **Operation Sequence:**
  1. Inject a deterministic first-attempt `PSQLException(SQLSTATE 40P01)` (and in a second sub-case, hold a real `FOR UPDATE` lock on `A` from a background connection using a `CountDownLatch` until `lock_timeout` triggers `55P03`, then release the lock before retry #2).
  2. Invoke `RetryFacade.executeTransfer(U1, 'K-RETRY-1', 25.00 USD, A -> B)`.
- **Concurrency Synchronization:** `CountDownLatch` coordinates lock acquisition and release deterministically (no `Thread.sleep`).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Attempt 1 rolls back on `40P01`/`55P03`; Attempt 2 succeeds with `201 Created` (`00000`).
- **Expected Final Account Balances:** `A = 75.00 USD`, `B = 25.00 USD`.
- **Expected Ledger & Transaction Counts:** `1` `POSTED` tx, `2` `ledger_entries`.
- **Expected Idempotency State:** `1` `COMPLETED` row for `K-RETRY-1`.
- **Expected Audit State:** `1` atomic `SUCCESS` audit row.
- **Commit / Rollback Expectations:** Attempt 1 rolls back; Attempt 2 opens a new DB transaction and commits.
- **Objective Pass/Fail Criteria:** PASS iff retry succeeds in `<= 3` attempts, `0` `25P02` errors occur, and exactly 1 transfer is posted.

---

### Group E — Idempotency, Replay & Authorization

---

#### `FTC-019` — Concurrent Duplicate Transfers with Equivalent Amount Representations
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Concurrent duplicate requests sharing `(userId, 'TRANSFER', key)` with numerically equivalent amounts (`"100"`, `"100.0"`, `"100.00"`) execute exactly once without `25P02` errors.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 500.00 USD`, `B = 0.00 USD`.
- **Operation Sequence:**
  Launch `3` concurrent threads for `U1`, all using `Idempotency-Key: K-DUP-EQ` and `A -> B`, with amount literals `"100"`, `"100.0"`, and `"100.00"`.
- **Concurrency Synchronization:** `CyclicBarrier(3)` releases all 3 threads simultaneously; `CountDownLatch(3)` awaits completion.
- **Expected HTTP Result / PostgreSQL SQLSTATE:** All 3 return `201 Created` with identical `transactionId` and `referenceCode`; `0` PostgreSQL `25P02` (`in_failed_sql_transaction`) errors.
- **Expected Final Account Balances:** `A = 400.00 USD`, `B = 100.00 USD`.
- **Expected Ledger & Transaction Counts:** Exactly `1` `POSTED` tx, `2` `ledger_entries`.
- **Expected Idempotency State:** Exactly `1` `COMPLETED` row with SHA-256 of canonical `"100.00"`.
- **Expected Audit State:** Exactly `1` atomic `SUCCESS` audit row.
- **Commit / Rollback Expectations:** 1 thread commits; 2 threads unblock from `INSERT ... ON CONFLICT DO NOTHING`, read committed row in a healthy transaction, and replay.
- **Objective Pass/Fail Criteria:** PASS iff `A == 400.00`, `B == 100.00`, all 3 responses contain the same `transactionId`, and ledger count == 2.

---

#### `FTC-020` — Same `Idempotency-Key` with Different Request Payload
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Reusing an idempotency key with modified parameters (amount, accounts, or currency) is rejected with `409 Conflict`.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 500.00 USD`, `B = 0.00 USD`; transfer `K-CONFLICT` (`50.00 USD`, `A -> B`) already `COMPLETED`.
- **Operation Sequence:**
  Submit `POST /api/v1/transfers` as `U1` with `Idempotency-Key: K-CONFLICT` and amount `"75.00"` (different payload).
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** `409 Conflict` (`IDEMPOTENCY_KEY_CONFLICT`).
- **Expected Final Account Balances:** `A = 450.00 USD`, `B = 50.00 USD` (unchanged from original transfer).
- **Expected Ledger & Transaction Counts:** Still `1` `POSTED` tx, `2` `ledger_entries`.
- **Expected Idempotency State:** Original `COMPLETED` row unchanged.
- **Expected Audit State:** `+1` post-TX `DENIED` audit row (`event_type = 'IDEMPOTENCY_CONFLICT'`).
- **Commit / Rollback Expectations:** Primary TX rolls back; post-TX audit commits separately.
- **Objective Pass/Fail Criteria:** PASS iff HTTP status == `409`, balances/ledger unchanged, and `DENIED` audit row persisted.

---

#### `FTC-021` — Transient Infrastructure Failure Followed by Successful Retry
- **Severity:** `HIGH` (Release-Blocking)
- **Financial Invariant:** Transient infrastructure failures roll back without permanently consuming the idempotency key.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `A = 100.00 USD`, `B = 0.00 USD`.
- **Operation Sequence:**
  1. Trigger a simulated DB connection drop / transient `SQLTransientConnectionException` mid-transfer for `K-TRANSIENT` (`20.00 USD`, `A -> B`).
  2. Verify DB has no `K-TRANSIENT` record.
  3. Retry the exact request with `Idempotency-Key: K-TRANSIENT`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Step 1: `503 Service Unavailable` / `500`; Step 3: `201 Created`.
- **Expected Final Account Balances:** `A = 80.00 USD`, `B = 20.00 USD`.
- **Expected Ledger & Transaction Counts:** `1` `POSTED` tx, `2` `ledger_entries`.
- **Expected Idempotency State:** `1` `COMPLETED` row for `K-TRANSIENT`.
- **Expected Audit State:** `1` atomic `SUCCESS` audit row from Step 3.
- **Commit / Rollback Expectations:** Step 1 rolls back completely; Step 3 commits cleanly.
- **Objective Pass/Fail Criteria:** PASS iff Step 1 leaves `0` `IN_PROGRESS` keys and Step 3 posts exactly `20.00 USD`.

---

#### `FTC-022` — Cached Idempotency Response Authorization Check
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Authorization and caller active status MUST be verified **before** replaying any cached idempotency response.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `U1` completed transfer `K-AUTH-REPLAY` (`50.00 USD` from `A` to `B`).
- **Operation Sequence:**
  1. Suspend `U1` (`users.status = 'SUSPENDED'`).
  2. Replay `POST /api/v1/transfers` as `U1` with `Idempotency-Key: K-AUTH-REPLAY` and identical payload.
  3. In a second sub-case, have `U2` attempt `POST /api/v1/transfers` with `sourceAccountId = A` (owned by `U1`) and `Idempotency-Key: K-AUTH-REPLAY`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Both attempts return `403 Forbidden`; cached `201` response body is **never** returned.
- **Expected Final Account Balances:** Unchanged.
- **Expected Ledger & Transaction Counts:** Unchanged (`1` tx, `2` entries).
- **Expected Idempotency State:** `U1`'s original `COMPLETED` row unchanged; `0` rows created for `U2`.
- **Expected Audit State:** `+2` post-TX `DENIED` audit rows.
- **Commit / Rollback Expectations:** No financial mutation; post-TX `DENIED` audit rows commit.
- **Objective Pass/Fail Criteria:** PASS iff both requests receive `403 Forbidden` with zero cached transaction details leaked and `DENIED` audit entries persisted.

---

### Group F — Reversals

---

#### `FTC-023` — Concurrent Duplicate Reversals of Same `POSTED` Transaction
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** A `POSTED` transaction can be reversed at most once (`uq_ft_single_active_reversal`), and the reversal must exact-mirror original entries with opposite directions.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `POSTED` transfer `TX1` (`60.00 USD`, `A -> B`); `A = 40.00 USD`, `B = 60.00 USD`.
- **Operation Sequence:**
  Launch `2` concurrent `ADMIN` threads submitting `POST /api/v1/transactions/{TX1}/reverse` with distinct idempotency keys `R-1` and `R-2`.
- **Concurrency Synchronization:** `CyclicBarrier(2)` aligns both threads before invoking `ReversalService`; `CountDownLatch(2)` awaits completion.
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Exactly `1` returns `201 Created`; the other returns `409 Conflict` (`ALREADY_REVERSED`).
- **Expected Final Account Balances:** `A = 100.00 USD`, `B = 0.00 USD`.
- **Expected Ledger & Transaction Counts:** `2` transactions (`TX1` = `REVERSED`, `REV1` = `POSTED`); `4` total `ledger_entries` (`REV1` has `DEBIT B 60.00` and `CREDIT A 60.00`).
- **Expected Idempotency State:** Winning key = `COMPLETED`; losing key = `FAILED` (`409`) or rolled back per conflict policy.
- **Expected Audit State:** `1` atomic `REVERSAL_POSTED` (`SUCCESS`) audit row.
- **Commit / Rollback Expectations:** Exactly 1 reversal commits; 2nd cannot create a duplicate reversal.
- **Objective Pass/Fail Criteria:** PASS iff `A == 100.00`, `B == 0.00`, `COUNT(REVERSAL tx for TX1) == 1`, and reversal entries are exact opposite mirrors of `TX1`.

---

#### `FTC-024` — Insufficient Funds During Transaction Reversal
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** Reversals fail with HTTP `422 INSUFFICIENT_FUNDS` if the original recipient has insufficient balance; no admin overdraft override is permitted.
- **Required Database Role:** `ledger_runtime`.
- **Initial Database State:** `TX1` (`60.00 USD`, `A -> B`) is `POSTED`; `B` subsequently transferred `50.00 USD` to `C`, leaving `A = 40.00 USD`, `B = 10.00 USD`, `C = 50.00 USD`.
- **Operation Sequence:**
  `ADMIN` submits `POST /api/v1/transactions/{TX1}/reverse` with `Idempotency-Key: R-INSUFF`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** `422 Unprocessable Entity` (`INSUFFICIENT_FUNDS`).
- **Expected Final Account Balances:** `A = 40.00 USD`, `B = 10.00 USD`, `C = 50.00 USD` (unchanged; `B` never goes negative).
- **Expected Ledger & Transaction Counts:** `TX1` remains `POSTED`; `1` `FAILED` reversal transaction with `0` ledger entries.
- **Expected Idempotency State:** `R-INSUFF` = `FAILED` (`422` response cached for deterministic replay).
- **Expected Audit State:** `1` atomic `FAILURE` audit row.
- **Commit / Rollback Expectations:** Deterministic `FAILED` reversal commits with `0` ledger entries.
- **Objective Pass/Fail Criteria:** PASS iff HTTP == `422`, `TX1.status == 'POSTED'`, `B.balance == 10.00`, and `0` reversal ledger entries exist.

---

### Group G — Audit Logging & Independent Reconciliation

---

#### `FTC-025` — Audit Behavior Under HikariCP Connection Pool Saturation
- **Severity:** `HIGH` (Release-Blocking)
- **Financial Invariant:** No nested `REQUIRES_NEW` audit transactions while holding financial locks; saturating the connection pool must never cause pool self-deadlocks.
- **Required Database Role:** `ledger_runtime` (configured with HikariCP `maximumPoolSize = 4`, `connectionTimeout = 5000ms`).
- **Initial Database State:** 10 customer accounts (`1000.00 USD` each).
- **Operation Sequence:**
  Launch `20` concurrent threads (5x pool size): `12` valid transfers (`10.00 USD`) and `8` unauthorized transfers (Customer `U1` attempting to debit `U2`'s account).
- **Concurrency Synchronization:** `CyclicBarrier(20)` releases all 20 threads simultaneously; `CountDownLatch(20)` awaits completion with a strict `15s` timeout.
- **Expected HTTP Result / PostgreSQL SQLSTATE:** `12` return `201 Created`; `8` return `403 Forbidden`; `0` HikariCP connection-timeout or self-deadlock errors.
- **Expected Final Account Balances:** Exact sum of all 12 valid transfers reflected; `0` unauthorized debits.
- **Expected Ledger & Transaction Counts:** `12` `POSTED` transactions, `24` `ledger_entries`.
- **Expected Idempotency State:** `12` `COMPLETED` rows.
- **Expected Audit State:** `12` atomic `SUCCESS` audit rows + `8` post-TX `DENIED` audit rows (`20` total).
- **Commit / Rollback Expectations:** All 12 valid transfers commit atomically with their audit rows; all 8 denials record audit rows after releasing primary resources.
- **Objective Pass/Fail Criteria:** PASS iff all 20 threads finish within timeout, `0` `SQLTransientConnectionException` / pool starvation errors occur, and `20/20` audit rows exist.

---

#### `FTC-026` — Independent Reconciliation of Deliberately Corrupted Privileged Test Fixture
- **Severity:** `CRITICAL` (Release-Blocking)
- **Financial Invariant:** `reconciliation_runs` independently detects any disagreement between `accounts.balance` and `SUM(signed ledger_entries)` without silently overwriting balances.
- **Required Database Role:** `ledger_migrator` (fixture corruption) + `ledger_runtime` (reconciliation execution).
- **Initial Database State:** `A = 100.00 USD` (funded via valid `OPENING_FUNDING` of `100.00 USD`).
- **Operation Sequence:**
  1. Run reconciliation (baseline) -> verify `MATCHED`.
  2. As `ledger_migrator`, deliberately corrupt materialized balance: `UPDATE ledger.accounts SET balance = 125.00 WHERE id = :A`.
  3. Trigger reconciliation (`POST /api/v1/admin/reconciliation/run` or `ReconciliationService.run()`).
  4. Re-query `ledger.accounts` and `ledger.reconciliation_runs`.
- **Concurrency Synchronization:** N/A (Single-threaded).
- **Expected HTTP Result / PostgreSQL SQLSTATE:** Step 1: `200 OK` (`status = 'MATCHED'`); Step 3: `200 OK` (`status = 'MISMATCH_DETECTED'`).
- **Expected Final Account Balances:** `A.balance` remains `125.00` (reconciliation **must not** auto-heal/overwrite).
- **Expected Ledger & Transaction Counts:** Unchanged (`1` `POSTED` tx, `2` entries summing to `100.00` for `A`).
- **Expected Idempotency State:** Unchanged.
- **Expected Audit State:** Critical mismatch alert recorded in `audit_logs`.
- **Commit / Rollback Expectations:** Reconciliation snapshot runs in `REPEATABLE READ READ ONLY`; `reconciliation_runs` result commits cleanly.
- **Objective Pass/Fail Criteria:** PASS iff `reconciliation_runs.status == 'MISMATCH_DETECTED'`, `discrepancies_found == 1`, `discrepancy_details` contains `{accountId: A, materializedBalance: 125.00, ledgerBalance: 100.00, delta: 25.00}`, and `A.balance` is not silently altered.

---

## 4. Coverage Matrix by Financial Invariant

| Financial Invariant | Covering Test IDs |
|---|---|
| `SECURITY DEFINER` hardening (`search_path`/`pg_temp`, schema qualification, `PUBLIC` revoke) | `FTC-001`, `FTC-008` |
| Ledger, audit & transaction immutability (`UPDATE`/`DELETE`/`TRUNCATE`/late `INSERT`) | `FTC-002`, `FTC-011` |
| Runtime role privilege isolation & anti-escalation | `FTC-002`, `FTC-003`, `FTC-004`, `FTC-005`, `FTC-006`, `FTC-007` |
| Transaction-specific double-entry & commit-time deferred integrity | `FTC-009`, `FTC-010`, `FTC-012` |
| Controlled atomic materialized balance & rollback atomicity | `FTC-003`, `FTC-004`, `FTC-013` |
| Monetary precision (V1 `TRY`/`USD`/`EUR`, 2 decimals, finite, no coercion, overflow bounds) | `FTC-014`, `FTC-015` |
| Concurrency control, non-negative balance, deterministic locking & deadlock retry | `FTC-016`, `FTC-017`, `FTC-018` |
| Scoped indefinite idempotency, equivalent amount hashing, conflict & auth-before-replay | `FTC-006`, `FTC-019`, `FTC-020`, `FTC-021`, `FTC-022` |
| Single-reversal guarantee, exact mirroring & insufficient-funds rejection (`422`) | `FTC-023`, `FTC-024` |
| Pool-safe atomic/post-TX audit logging | `FTC-020`, `FTC-022`, `FTC-025` |
| Independent ledger-to-balance reconciliation | `FTC-017`, `FTC-026` |
