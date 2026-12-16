# FinLedger — Independent QA FTC Coverage Matrix (Acceptance Run)

> **QA Integration Branch:** `qa/task-002b-acceptance`  
> **Financial Core Under Test:** `020dec2b92b001be009d95258b8d2ce5f131a08d`  
> **Policy:** Mandatory schema/function assertions enforced (`assertFinancialSchemaReady`, `assertPostingFunctionsReady`); zero soft assumptions; only genuinely HTTP/JWT-dependent tests (`FTC-022`, `FTC-025`) remain pending until `TASK-003B`.

| FTC ID | Priority | Severity | Test Class & Method | Status | Notes |
|---|---|---|---|---|---|
| `FTC-001` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc001_securityDefinerSearchPathPgTempOrderingAndPublicRevocation` | `PASS` | Verified `pg_catalog, ledger, pg_temp`, `PUBLIC` revoke, private `apply_posting` revoked |
| `FTC-002` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc002_immutableTablesRejectUpdateDeleteTruncateUnderRuntimeAndMigrator` | `PASS` | Runtime `42501`; migrator `TRUNCATE CASCADE` -> `23001` |
| `FTC-003` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc003_runtimeCannotDirectlyUpdateBalanceOrInsertLedgerEntries` | `PASS` | Direct balance update & ledger insert -> `42501` |
| `FTC-004` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc004_runtimeCannotCreateAccountWithNonZeroInitialBalance` | `PASS` | Positive and negative opening balances rejected |
| `FTC-005` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc005_runtimeCannotModifyAccountCurrencyCategoryOwnershipOrNegativePolicy` | `PASS` | All 6 protected columns -> `42501`; `status` freeze succeeds |
| `FTC-006` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc006_runtimeCannotModifyOrDeleteCommittedIdempotencyKeys` | `PASS` | Real linked `COMPLETED` key protected against `UPDATE`/`DELETE`/`TRUNCATE` |
| `FTC-007` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc007_runtimeRoleCannotEscalatePrivilegesOrAlterSchema` | `PASS` | Role/schema escalation blocked (`42501` + ineffective `GRANT`) |
| `FTC-008` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc008_directPostingFunctionRejectsMalformedAndUnauthorizedParameters` | `PASS` | Cross-user, self-transfer, cross-ccy, role, precision, suspended replay all blocked |
| `FTC-009` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc009_balancedEntriesWithIncorrectAmountsRejectedAtCommit` | `PASS` | Real JDBC `COMMIT` rejected (`P0001`) |
| `FTC-010` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc010_balancedEntriesWithIncorrectAccountsOrDirectionsRejectedAtCommit` | `PASS` | Real JDBC `COMMIT` rejected (`P0001`) |
| `FTC-011` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc011_lateLedgerInsertionIntoFinalizedTransactionRejectedImmediately` | `PASS` | Immediate `23001` from `trg_ledger_entries_insert_guard` |
| `FTC-012` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc012_committingPendingOrInvalidFailedTransactionRejectedAtCommit` | `PASS` | Real JDBC `COMMIT` rejected (`P0001`) for `PENDING` and invalid `FAILED` |
| `FTC-013` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc013_partialPostingRollbackLeavesZeroStateAndUnconsumedKey` | `PASS` | Rollback leaves zero state; same-key retry succeeds |
| `FTC-014` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc014_excessPrecisionScaleCoercionAndNonFiniteNumericsRejected` | `PASS` | Scale `22023`, `NaN` `23514`, `Infinity` `22003`/`23514` |
| `FTC-015` | P1-INTEGRITY | HIGH | `FinancialIntegrityAdversarialTests#ftc015_monetaryMaximumBoundsAndOverflowEnforced` | `PASS` | `999999999999999.99` succeeds; `+0.01` overflow -> `23514` |
| `FTC-016` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc016_concurrentCompetingTransfersPreventNegativeBalanceAndDoubleSpend` | `PASS` | 5x `40.00` from `100.00`: 2x `201`, 3x `422`, final `20.00`/`80.00` |
| `FTC-017` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc017_oppositeDirectionConcurrentTransfersHaveZeroDeadlocksAndConserveBalance` | `PASS` | 20 opposite transfers: 20x `201`, 0 deadlocks, `1000.00`/`1000.00` |
| `FTC-018` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc018_deadlockAndLockTimeoutRetryInFreshTransactionSucceeds` | `PASS` | Real `55P03` lock timeout + fresh-TX retry -> `75.00`/`25.00` |
| `FTC-019` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc019_concurrentDuplicateTransfersWithEquivalentAmountsPostOnceWithout25P02` | `PASS` | `"100"`, `"100.0"`, `"100.00"` -> 1 posting, identical `txId`, `400.00`/`100.00` |
| `FTC-020` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc020_duplicateKeyWithDifferentPayloadRejectedWithConflict` | `PASS` | Changed payload -> `FL409`, balances unchanged |
| `FTC-021` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc021_transientFailureRollsBackWithoutConsumingIdempotencyKey` | `PASS` | Abrupt close rollback + same-key retry -> `80.00`/`20.00` |
| `FTC-022` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc022_cachedIdempotencyReplayRequiresActiveAuthorization` | `PENDING_JWT` | HTTP/JWT end-to-end pending `TASK-003B` (DB-layer suspended replay verified in `FTC-008`) |
| `FTC-023` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc023_concurrentDuplicateReversalsAllowAtMostOneReversal` | `PASS` | 2 concurrent reversals: 1x `201`, 1x `FL410`, `100.00`/`0.00` |
| `FTC-024` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc024_reversalWithInsufficientRecipientFundsFailsWithNoOverdraft` | `PASS` | Recipient spent funds -> `422 INSUFFICIENT_FUNDS`, no overdraft |
| `FTC-025` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc025_auditLoggingUnderConnectionPoolSaturationHasZeroSelfDeadlocks` | `PENDING_JWT` | HTTP/JWT burst pending `TASK-003B` (service-layer 4-conn/20-worker burst verified in `RecoveryTests`) |
| `FTC-026` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc026_reconciliationDetectsCorruptedPrivilegedFixtureWithoutAutoOverwrite` | `PASS` | `100.00` -> `125.00` drift detected with delta `25.00` |
| `QA-SEC-DRIFT` | P2-SECURITY | HIGH | `FinancialSecurityAdversarialTests#qa_exactRuntimeAllowlistAndDriftRemediationViaFlywayMigration` | `PASS` | Exact 15-grant allowlist + drift remediated by Flyway re-run (`${flyway:timestamp}`) |
| `QA-SEC-IDENTITY` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#qa_runtimeCannotMintAdminOrAuditorOrEscalateExistingUserRole` | `PASS` | Runtime cannot insert `ADMIN`/`AUDITOR` or update `role`/`status`/`password_hash` (`42501`) |
