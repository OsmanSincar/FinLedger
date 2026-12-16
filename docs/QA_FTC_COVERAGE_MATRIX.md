# FinLedger — Independent QA FTC Coverage Matrix

> **Branch:** `qa/task-002b-financial-tests` (based on approved `main` commit `61d06cd`)  
> **Financial Core Inspection:** `feature/task-002b-financial-core` inspected in read-only mode — currently at `893bdc8` (zero financial-core commits landed yet).  
> **Policy:** No placeholder assertions; unavailable scenarios are explicitly gated via JUnit 5 `Assumptions` (`SKIPPED`) or `@Disabled("PENDING_JWT")` rather than falsely marked passing.

| FTC ID | Priority | Severity | Test Class & Method | Current Status | Blocker / Dependency |
|---|---|---|---|---|---|
| `FTC-001` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc001_securityDefinerSearchPathPgTempOrderingAndPublicRevocation` | `SKIPPED` | Awaiting `TASK-002B` posting functions |
| `FTC-002` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc002_immutableTablesRejectUpdateDeleteTruncateUnderRuntimeAndMigrator` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-003` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc003_runtimeCannotDirectlyUpdateBalanceOrInsertLedgerEntries` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-004` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc004_runtimeCannotCreateAccountWithNonZeroInitialBalance` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-005` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc005_runtimeCannotModifyAccountCurrencyCategoryOwnershipOrNegativePolicy` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-006` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc006_runtimeCannotModifyOrDeleteCommittedIdempotencyKeys` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-007` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc007_runtimeRoleCannotEscalatePrivilegesOrAlterSchema` | `EXECUTED_PASS` | Verified on `main` (`61d06cd`) |
| `FTC-008` | P2-SECURITY | CRITICAL | `FinancialSecurityAdversarialTests#ftc008_directPostingFunctionRejectsMalformedAndUnauthorizedParameters` | `SKIPPED` | Awaiting `TASK-002B` posting functions |
| `FTC-009` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc009_balancedEntriesWithIncorrectAmountsRejectedAtCommit` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-010` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc010_balancedEntriesWithIncorrectAccountsOrDirectionsRejectedAtCommit` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-011` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc011_lateLedgerInsertionIntoFinalizedTransactionRejectedImmediately` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-012` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc012_committingPendingOrInvalidFailedTransactionRejectedAtCommit` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-013` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc013_partialPostingRollbackLeavesZeroStateAndUnconsumedKey` | `SKIPPED` | Awaiting `TASK-002B` posting functions |
| `FTC-014` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc014_excessPrecisionScaleCoercionAndNonFiniteNumericsRejected` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-015` | P1-INTEGRITY | HIGH | `FinancialIntegrityAdversarialTests#ftc015_monetaryMaximumBoundsAndOverflowEnforced` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `FTC-016` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc016_concurrentCompetingTransfersPreventNegativeBalanceAndDoubleSpend` | `SKIPPED` | Awaiting `TASK-002B` service/functions |
| `FTC-017` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc017_oppositeDirectionConcurrentTransfersHaveZeroDeadlocksAndConserveBalance` | `SKIPPED` | Awaiting `TASK-002B` service/functions |
| `FTC-018` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc018_deadlockAndLockTimeoutRetryInFreshTransactionSucceeds` | `SKIPPED` | Awaiting `TASK-002B` retry facade/functions |
| `FTC-019` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc019_concurrentDuplicateTransfersWithEquivalentAmountsPostOnceWithout25P02` | `SKIPPED` | Awaiting `TASK-002B` service/functions |
| `FTC-020` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc020_duplicateKeyWithDifferentPayloadRejectedWithConflict` | `SKIPPED` | Awaiting `TASK-002B` service/functions |
| `FTC-021` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc021_transientFailureRollsBackWithoutConsumingIdempotencyKey` | `SKIPPED` | Awaiting `TASK-002B` service/functions |
| `FTC-022` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc022_cachedIdempotencyReplayRequiresActiveAuthorization` | `PENDING_JWT` | Awaiting `TASK-003` stateless JWT |
| `FTC-023` | P3-CONCURRENCY | CRITICAL | `FinancialConcurrencyAdversarialTests#ftc023_concurrentDuplicateReversalsAllowAtMostOneReversal` | `SKIPPED` | Awaiting `TASK-002B` reversal service |
| `FTC-024` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc024_reversalWithInsufficientRecipientFundsFailsWithNoOverdraft` | `SKIPPED` | Awaiting `TASK-002B` reversal service |
| `FTC-025` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#ftc025_auditLoggingUnderConnectionPoolSaturationHasZeroSelfDeadlocks` | `PENDING_JWT` | Awaiting `TASK-002B` + `TASK-003` JWT |
| `FTC-026` | P1-INTEGRITY | CRITICAL | `FinancialIntegrityAdversarialTests#ftc026_reconciliationDetectsCorruptedPrivilegedFixtureWithoutAutoOverwrite` | `SKIPPED` | Awaiting `TASK-002B` financial schema |
| `QA-SEC-DRIFT` | P2-SECURITY | HIGH | `FinancialSecurityAdversarialTests#qa_detectsUnexpectedManuallyIntroducedRuntimeGrants` | `EXECUTED_PASS` | Verified on `main` (`61d06cd`) |
| `QA-CONC-BARRIER` | P3-CONCURRENCY | HIGH | `FinancialConcurrencyAdversarialTests#qa_deterministicBarrierAndPostgresRowLockingHarnessVerification` | `EXECUTED_PASS` | Verified on `main` (`61d06cd`) |
