# TASK-004A security and observability

## Migration

Deploy with the normal Flyway migration job. The ledger owner must own the schema, tables, sequences and routines managed by the privilege policy. The afterMigrate callback runs on every successful Flyway migrate invocation, including when no scripts apply. It resets direct PUBLIC and ledger_runtime grants and reapplies the named allowlist with no grant options. Failure makes the migration command fail, so the Compose migration dependency blocks app startup. A failed callback does not undo versioned migrations that Flyway already committed. Correct the ownership or policy error, then rerun migration.

The static repeatable file preserves the original Flyway script identity. An existing database records its new checksum once. Existing history rows and V1–V6 checksums stay intact. The callback adds no row per invocation. Review ownership and migrate before starting the app after a grant change. Owner or administrator changes still take effect until the next remediation run.

## REST coverage

Maven clean verify discovered 103 cases. It passed 101 with zero failures and zero errors. The independent QA source tests are identical to the acceptance branch. Its two JWT-dependent cases remain explicitly disabled. The security suite verifies consecutive Flyway invocations with no history growth, including a failed callback on an already migrated schema.

The following methods are in FinancialRestTests. They use fixture principals, real Spring method authorization and disposable PostgreSQL. FinledgerApplicationTests makes real HTTP requests to the still-closed financial routes. JWT integration owns signed-token HTTP cases.

| Operation | Contract coverage |
| --- | --- |
| POST /accounts | accountContractsAndValidation |
| GET /accounts/{id} | accountContractsAndValidation |
| PATCH /accounts/{id}/status | accountContractsAndValidation |
| GET /accounts/{id}/balance | accountContractsAndValidation |
| GET /accounts/{id}/transactions | postingHeadersReplayAndHistory |
| POST /accounts/{id}/opening-funding | privilegedFundingAndReconciliation |
| POST /accounts/{id}/deposits | privilegedFundingAndReconciliation |
| POST /accounts/{id}/withdrawals | privilegedFundingAndReconciliation |
| POST /transfers | postingHeadersReplayAndHistory, malformedInputsAndReconciliationPageErrors, unavailablePostingReturnsSanitized503 |
| GET /transactions/{id} | postingHeadersReplayAndHistory, malformedInputsAndReconciliationPageErrors |
| POST /transactions/{id}/reversals | postingHeadersReplayAndHistory, malformedInputsAndReconciliationPageErrors |
| GET /reconciliation/runs | privilegedFundingAndReconciliation, malformedInputsAndReconciliationPageErrors |
| GET /reconciliation/runs/{id} | privilegedFundingAndReconciliation, malformedInputsAndReconciliationPageErrors |
| POST /reconciliation/runs | privilegedFundingAndReconciliation |

## Metrics

| Prometheus metric | Meaning |
| --- | --- |
| financial_operations_total | Posting invocations by operation and outcome. TRANSFER and REVERSAL expose success, failure and rejection outcomes. insufficient_funds is its own outcome. |
| financial_idempotency_total | Replay and conflict counts. A replay counts as an invocation and does not represent a second settlement. |
| financial_transaction_duration_seconds_count, _sum, _max | Time spent in the posting service by operation and outcome, including retries and backoff. |
| financial_retry_total | Eligible retry attempts by fixed SQLSTATE 40P01 or 55P03. |
| financial_reconciliation_runs_total | Persisted reports by matched or mismatch outcome. |
| financial_reconciliation_discrepancies_total | Number of discrepancies in persisted runs. |
| financial_audit_persistence_failures_total | Best-effort audit writes that failed after the main transaction rolled back. |
| hikaricp_connections_active, _idle, _pending, _max | Connection usage, waiters and configured pool capacity. |

Posting, retry, reconciliation and audit fallback logs use structured JSON with fixed fields. The server generates an X-Correlation-Id per HTTP request, returns it in the response, and propagates it to posting logs and audit records. Logs omit request payloads, credentials and financial identifiers. Metrics contain no user, account or idempotency identifiers. Meters register on first use, so unused financial series can be absent.

## Local Compose monitoring

First follow the main README to configure and provision a development database. Create unique random passwords of at least 24 characters in `secrets/finledger_metrics_password` and `secrets/finledger_grafana_password`, with the password as the only line in each file. Save them as UTF-8 without a BOM and restrict access. The directory is ignored by Git. Generate passwords with a password manager.

```powershell
docker compose -f compose.yaml -f compose.monitoring.yaml --profile monitoring config --quiet
docker compose -f compose.yaml -f compose.monitoring.yaml --profile monitoring up --build -d
```

Open Prometheus at [localhost:9090](http://localhost:9090/targets) and confirm the finledger target is UP. Open Grafana at [localhost:3000](http://localhost:3000) and sign in as admin using the Grafana secret. The Prometheus data source is preconfigured. In Explore try `up{job="finledger"}` and `hikaricp_connections_active / hikaricp_connections_max`. The Prometheus UI is for local use and binds to loopback. The app serves metrics to the dedicated scrape user over the local Compose network. This credential grants no financial API or JWT access. Use a protected network and TLS for scrapes outside local development. Grafana and Prometheus data are ephemeral in this setup.

For a host-run app, add the monitoring profile to the local profile and set FINLEDGER_MONITORING_PASSWORD_FILE to an absolute path. The base profile exposes health only. The monitoring profile adds authenticated GET /actuator/prometheus. Keep that exact endpoint matcher when integrating the JWT chain.
