# TASK-002B implementation and verification

This module simulates settlement on a single PostgreSQL 17 primary. No real funds, financial HTTP routes or external connections are involved. Use the [design](DATABASE_DESIGN.md), [domain rules](FINANCIAL_DOMAIN.md) and [test contract](FINANCIAL_TEST_CONTRACT.md) alongside these implementation notes.

## Deployment and trust

Start from approved infrastructure commit 61d06cd. Follow the [setup instructions](../README.md) with a dedicated database. Preserve the original V1 row and checksum 1160129754. Run the administrative provisioner, then the migration job, then start the application. Keep existing credentials, database name and volume on upgrade. Run the migration job after credential rotation even if the service was already provisioned.

| Script | Responsibility |
| --- | --- |
| V2 | Users, TRY, USD and EUR |
| V3 | Accounts, three system accounts per currency |
| V4 | Transaction headers and journal |
| V5 | Permanent keys, audits and reconciliation results |
| V6 | Guards, deferred constraints, private posting implementation and two publicized entry points |
| R__grant_ledger_runtime_privileges | Reset schema object ACLs and reapply the financial allowlist on each Flyway deployment |

The repeatable script includes Flyway's timestamp placeholder. Its history grows with deployments. It assumes a dedicated ledger schema. Review any new objects or grants before deploying. The infrastructure provisioner preserves explicit runtime grants, including unauthorized manual grants. The subsequent migration removes table, column, sequence and routine drift. Provisioning alone cannot certify the financial ACL. A manual grant can take effect immediately until removed. Control owner access and monitor changes.

| Object | ledger_runtime |
| --- | --- |
| ledger schema | USAGE |
| users | SELECT, INSERT, UPDATE. Trigger restricts new users to active customers and protects identity and authorization fields. |
| currencies, financial_transactions, ledger_entries | SELECT |
| accounts | SELECT, INSERT with zero balance, UPDATE only status, version and updated_at |
| audit_logs | SELECT, INSERT |
| idempotency_keys | SELECT, INSERT. Only an unfinished claim may be inserted directly and cannot commit unfinished. |
| reconciliation_runs | SELECT, INSERT, UPDATE |
| post_financial_transaction, post_reversal_transaction | EXECUTE |
| Other ledger routines, sequences, Flyway history | No grants |

The administrator finledger provisions roles. The migration owner ledger_migrator owns the ledger schema. Both are trusted. The runtime has the approved broad read rights including user hashes and cached responses. Keep database credentials and raw queries inaccessible to clients. This design has no database-level proof of end-user identity. Anyone with a runtime connection could assert another active actor, submit an otherwise valid posting, insert an audit row or modify permitted metadata. SQL checks actor status, role and ownership, including on replay. They cannot authenticate the holder of an actor UUID.

The future authentication integration must supply a trusted CurrentPrincipal bean from verified credentials. Without it the services deny user actions. No service accepts the actor as a request parameter. The internal service tests exercise policy with known fixture identities. End-to-end JWT and financial HTTP tests remain pending.

## Services and accounting

Money uses exact decimal arithmetic with two digits, bounds of ±999999999999999.99 and a minimum posting of 0.01. Service validation rejects inexact inputs before JDBC. SQL takes unconstrained numeric and independently checks precision and finite values. PostgreSQL numeric(19,2) storage may coerce scale for a privileged raw write, so all posting inputs must go through the functions.

AccountService opens checking and savings accounts, reads balances and settled journal history, and lets administrators freeze, reactivate or close accounts. Closing requires zero balance and is terminal. PostingService exposes opening, deposit, withdraw, transfer and reverse. Opening funding is restricted to accounts without journal history. Reserve IDs are derived by currency. A debit increases reserves and decreases customer liabilities. A credit has the opposite effect.

Both SECURITY DEFINER wrappers use pg_catalog, ledger, pg_temp in that order and delegate to ledger.apply_posting, which has no runtime EXECUTE grant. The function recomputes the SHA-256 digest using UTF-8, normalized description and exact decimal values. Reversals hash REVERSAL, original UUID and memo. Claims serialize by user, operation and key. Identical authorized requests replay the original result. Changed content fails with 409. A competing reversal conflicts and rolls back its losing key.

The function locks the original header for a reversal, then both accounts in ascending UUID order. An accepted posting updates the two balances and inserts the debit and credit snapshots before finalization. Reversal swaps the original accounts. Commit checks both exact two-leg journals, thereby proving the mirror. Insufficient funds, frozen or closed accounts, inactive currency and repeated opening persist 422 failures with no journal entries. Input errors, overflow and unexpected exceptions roll back. A cumulative overflow returns 422 without consuming the key, following FTC-015.

FinancialWork owns the outer READ COMMITTED boundary and rejects nested use. Each attempt has a three-second lock timeout and a ten-second statement timeout. Only 40P01 and 55P03 retry, at most three attempts with jitter. Financial outcomes include an atomic audit. Denials and rolled-back failures use another connection only after rollback. When this audit fails, the application emits a critical event and increments financial.audit.persistence.failures. A process crash or complete outage can still lose a post-rollback audit.

ReconciliationService checks every account against signed journal totals and every currency against its trial balance in a read-only repeatable-read transaction. A separate write stores the report and any mismatch alert. It never adjusts balances. The job runs hourly per application instance and on demand for administrators and auditors. A database outage can prevent report persistence.

## Verification

Run `.\mvnw.cmd -B -ntp clean verify` with Docker running. The 34 infrastructure tests include an upgrade fixture that runs only the original V1 before provisioning. Each financial case uses its own database cloned from a migrated template inside a disposable container. Missing tables or posting functions fail setup. Direct SQL assertions read committed state. No test requires the development database.

| FTC | Executable check |
| --- | --- |
| 001 | Definer owner, search path, EXECUTE and shadow objects. TEMP enabled only for the disposable experiment. |
| 002 | Runtime 42501 and owner 23001. TRUNCATE CASCADE reaches the trigger past FK checks. |
| 003 | Direct balance and journal writes denied |
| 004 | Both signs of nonzero starting balance rejected |
| 005 | Six protected fields denied, permitted freeze succeeds |
| 006 | Final keys resist edit, deletion and truncation |
| 007 | No schema or role escalation. PostgreSQL can warn 01007 on ineffective GRANT. A following write must fail. |
| 008 | Invalid SQL parameters, ownership and account categories |
| 009 | Balanced 75 legs against 100 fail at JDBC commit |
| 010 | Wrong recipient and reserve direction fail at commit |
| 011 | Late inserts blocked for posted, reversed and failed headers |
| 012 | Pending, failed with entries, empty posted and unfinished keys fail at commit |
| 013 | After-function fault before commit rolls back, retry leaves 70 and 50 |
| 014 | Domain and SQL precision, nonfinite amounts and currency checks. HTTP parsing pending. |
| 015 | Exact upper bound, single and cumulative overflow |
| 016 | Five competing 40 transfers from 100, two settle, three fail, 20 and 80 remain |
| 017 | Twenty opposite transfers, 1000 each, zero retries |
| 018 | Injected 40P01 with distinct transaction IDs and real 55P03 with coordinated release, 75 and 25 |
| 019 | Three concurrent equivalent amounts, one posting, 400 and 100 |
| 020 | Changed payload conflicts, 450 and 50 |
| 021 | Injected 08006 after first leg, same-key retry leaves 80 and 20 |
| 022 | Suspension and ownership checked before replay internally. JWT pending. |
| 023 | Two reversal contenders, one settlement and one conflict, 100 and 0 |
| 024 | Spent funds prevent reversal, 40, 10 and 50 |
| 025 | Four pool connections, twenty workers, twelve posted and eight denied, 880 and 1120. HTTP/JWT burst pending. |
| 026 | Privileged 100 to 125 drift detected with delta 25, no automatic repair |

The independent QA branch is separate. Its original fixtures at 7c92f78 require alignment for nonzero seed balances, linked completed keys, the financial grant allowlist, FK-aware truncation and PostgreSQL infinity coercion. Its function-presence checks alone do not establish concurrency behavior. Use the service and SQL tests above as additional evidence. Re-run independent QA after fixture alignment before integration.
