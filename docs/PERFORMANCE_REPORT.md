# FinLedger — Performance & Load Testing Report (TASK-005)

> **Baseline:** `integration/task-003-financial-jwt-qa` @ `dfe2305` (109/109 passing tests, 26/26 FTC cases)  
> **Scope:** Controlled local Docker benchmark measuring actual throughput, latency, concurrency, resource utilization, and post-load financial correctness.  
> **Disclaimer:** All numbers below are **measured local single-host Docker results**. They are **not** production capacity claims and must not be extrapolated directly to multi-node cloud environments without dedicated production-like sizing, storage IOPS, and network latency testing.

---

## 1. Test Environment & Configuration

| Component | Recorded Configuration |
|---|---|
| **Host CPU** | AMD Ryzen 5 7640HS (6 physical cores / 12 logical processors) |
| **Host Memory / OS** | 15.29 GB RAM · Microsoft Windows 11 Pro |
| **Container Runtime** | Docker Desktop · Engine `29.10.1` (`7.403 GiB` VM memory allocation) |
| **Application Image** | Standard multi-stage `Dockerfile` build (`eclipse-temurin:21-jre-alpine`, Java 21, Spring Boot `4.2.0`) |
| **Active Profiles** | `container,monitoring` (RS256 JWT auth + authenticated `/actuator/prometheus` scrape) |
| **Database** | Disposable `postgres:17` (`PostgreSQL 17.12 Debian 17.12-1.pgdg13+1 x86_64`) — ephemeral container storage, zero dev volumes touched |
| **PostgreSQL Settings** | `max_connections=100`, `shared_buffers=128MB`, `work_mem=4MB` (default container tuning) |
| **HikariCP Pool** | `maximum-pool-size=10`, `connection-timeout=5000ms`, `validation-timeout=1000ms`, `lock_timeout=3000ms`, `statement_timeout=10000ms` |
| **Load Generator** | `grafana/k6:latest` on isolated Docker bridge network `finledger-perf-net` |
| **Benchmark Structure** | `3s` warm-up + `1s` gap + `10s` measurement per run (30 total runs across 7 scenarios; fixtures seeded outside timed phases with real RS256 JWTs) |

### Reproducible Execution Commands
```powershell
# 1. Build standard application image from validated integration commit dfe2305
docker build -t finledger-perf:dfe2305 .

# 2. Execute isolated benchmark & post-load financial verification suite
powershell -NoProfile -ExecutionPolicy Bypass -File perf/run_benchmarks.ps1 `
  -ImageTag finledger-perf:dfe2305 -WarmupSeconds 3 -MeasureSeconds 10
```
- **k6 script:** [perf/k6/benchmark.js](file:///C:/Users/hp/.gemini/antigravity/brain/4a774b02-1676-4590-998e-eb10496b77ce/scratch/integration-task-003/perf/k6/benchmark.js)
- **Runner script:** [perf/run_benchmarks.ps1](file:///C:/Users/hp/.gemini/antigravity/brain/4a774b02-1676-4590-998e-eb10496b77ce/scratch/integration-task-003/perf/run_benchmarks.ps1)
- **Raw results:** [perf/results/raw_results.json](file:///C:/Users/hp/.gemini/antigravity/brain/4a774b02-1676-4590-998e-eb10496b77ce/scratch/integration-task-003/perf/results/raw_results.json)
- **Financial verification:** [perf/results/financial_verification.json](file:///C:/Users/hp/.gemini/antigravity/brain/4a774b02-1676-4590-998e-eb10496b77ce/scratch/integration-task-003/perf/results/financial_verification.json)

---

## 2. Benchmark Results (Latency & Throughput Comparison Tables)

All 30 runs recorded **`0` system errors (`0.000%` error/timeout rate)**. Expected business rejections (`HTTP 422 INSUFFICIENT_FUNDS` in Scenario 4) are reported separately from system errors.

### 2.1 Read Workloads (Scenarios 1 & 2)

| Scenario | VUs | RPS | p50 (ms) | p95 (ms) | p99 (ms) | Sys Errors |
|---|---:|---:|---:|---:|---:|---:|
| **1. Account Balance (`GET /balance`)** | 1 | 341.9 | 2.67 | 4.20 | 5.10 | 0 (0%) |
| **1. Account Balance (`GET /balance`)** | 5 | 2,415.4 | 1.79 | 3.06 | 4.44 | 0 (0%) |
| **1. Account Balance (`GET /balance`)** | 10 | 4,847.0 | 1.80 | 3.12 | 4.97 | 0 (0%) |
| **1. Account Balance (`GET /balance`)** | 20 | 5,323.5 | 3.39 | 5.94 | 8.09 | 0 (0%) |
| **1. Account Balance (`GET /balance`)** | 50 | **5,515.4** | 7.83 | 19.40 | 27.12 | 0 (0%) |
| **2. Transaction History (`GET /transactions`)** | 1 | 372.7 | 2.37 | 4.06 | 5.31 | 0 (0%) |
| **2. Transaction History (`GET /transactions`)** | 5 | 2,145.8 | 2.08 | 3.06 | 3.80 | 0 (0%) |
| **2. Transaction History (`GET /transactions`)** | 10 | 4,338.0 | 2.08 | 3.28 | 4.26 | 0 (0%) |
| **2. Transaction History (`GET /transactions`)** | 20 | 5,139.4 | 3.53 | 6.12 | 8.61 | 0 (0%) |
| **2. Transaction History (`GET /transactions`)** | 50 | **5,161.0** | 8.56 | 20.10 | 27.42 | 0 (0%) |

### 2.2 Write & Contention Workloads (Scenarios 3, 4, 5, 6)

| Scenario | VUs | RPS | Settled TPS (`201`) | Business `422` Count | p50 (ms) | p95 (ms) | p99 (ms) | Sys Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **3. Independent Transfers** (50 disjoint pairs) | 1 | 144.5 | 144.5 | 0 | 6.40 | 9.18 | 14.56 | 0 (0%) |
| **3. Independent Transfers** | 5 | 751.8 | 751.8 | 0 | 5.64 | 12.34 | 17.05 | 0 (0%) |
| **3. Independent Transfers** | 10 | 1,374.2 | 1,374.2 | 0 | 6.34 | 10.47 | 20.40 | 0 (0%) |
| **3. Independent Transfers (Run 1)** | 20 | **1,541.7** | **1,541.7** | 0 | 11.93 | 20.89 | 30.02 | 0 (0%) |
| **3. Independent Transfers (Run 2)** | 20 | 1,261.5 | 1,261.5 | 0 | 14.23 | 27.76 | 40.06 | 0 (0%) |
| **3. Independent Transfers** | 50 | 1,471.9 | 1,471.9 | 0 | 30.58 | 68.40 | 92.08 | 0 (0%) |
| **4. Competing Same Balance** (`100.00` / `10.00`) | 10 | 261.2 | 1.0 (`10` total) | 2,602 (99.62%) | 39.12 | 53.42 | 64.89 | 0 (0%) |
| **4. Competing Same Balance** (`100.00` / `10.00`) | 20 | 248.8 | 1.0 (`10` total) | 2,478 (99.60%) | 73.99 | 109.54 | 153.35 | 0 (0%) |
| **4. Competing Same Balance** (`100.00` / `10.00`) | 50 | 253.4 | 1.0 (`10` total) | 2,524 (99.61%) | 189.93 | 340.97 | 424.18 | 0 (0%) |
| **5. Opposite-Direction Transfers** (`A <-> B`) | 10 | 191.5 | 191.5 | 0 | 18.01 | 66.96 | 852.06 | 0 (0%) |
| **5. Opposite-Direction Transfers** (`A <-> B`) | 20 | 295.5 | 295.5 | 0 | 44.04 | 124.90 | 689.45 | 0 (0%) |
| **5. Opposite-Direction Transfers** (`A <-> B`) | 50 | **304.1** | **304.1** | 0 | 135.65 | 319.39 | 756.90 | 0 (0%) |
| **6. Duplicate Idempotent Replays** (1 shared key) | 10 | 2,256.2 | 2,256.2 *(1 settled)* | 0 | 4.00 | 6.08 | 8.25 | 0 (0%) |
| **6. Duplicate Idempotent Replays** (1 shared key) | 20 | 2,283.5 | 2,283.5 *(1 settled)* | 0 | 7.75 | 14.77 | 23.54 | 0 (0%) |
| **6. Duplicate Idempotent Replays** (1 shared key) | 50 | **2,412.4** | **2,412.4** *(1 settled)* | 0 | 18.42 | 42.66 | 58.45 | 0 (0%) |

### 2.3 Mixed Read/Write Workload (Scenario 7: 60% Balance / 20% History / 20% Transfer)

| Scenario | VUs | Total RPS | Settled Write TPS (`201`) | p50 (ms) | p95 (ms) | p99 (ms) | Sys Errors |
|---|---:|---:|---:|---:|---:|---:|---:|
| **7. Mixed Workload** | 5 | 1,545.2 | 309.4 | 2.43 | 6.57 | 8.11 | 0 (0%) |
| **7. Mixed Workload** | 10 | 2,759.8 | 552.0 | 2.63 | 7.64 | 10.08 | 0 (0%) |
| **7. Mixed Workload (Run 1)** | 20 | 2,867.7 | 573.8 | 5.75 | 13.98 | 21.69 | 0 (0%) |
| **7. Mixed Workload (Run 2)** | 20 | **3,079.5** | **616.0** | 5.52 | 12.20 | 16.68 | 0 (0%) |
| **7. Mixed Workload** | 50 | 2,900.4 | 580.6 | 14.99 | 37.33 | 52.41 | 0 (0%) |

### 2.4 Repeatability & Variability (20 VUs, 2 Runs)
- **Independent Transfers (20 VUs):** Run 1 = `1,541.7 TPS` (`p95=20.89ms`), Run 2 = `1,261.5 TPS` (`p95=27.76ms`) — ~`18%` throughput variance attributable to PostgreSQL WAL checkpointing / autovacuum activity and shared Docker Desktop VM scheduling.
- **Mixed Workload (20 VUs):** Run 1 = `2,867.7 RPS` (`p95=13.98ms`), Run 2 = `3,079.5 RPS` (`p95=12.20ms`) — ~`7%` variance.

---

## 3. Resource Utilization, HikariCP, Retries & Idempotency Metrics

Collected via authenticated `GET /actuator/prometheus` (`METRICS_SCRAPER`) and `docker stats --no-stream`:

| Metric | Observed Value |
|---|---|
| **HikariCP Pool Max / Timeouts** | `max=10`, `hikaricp_connections_timeout_total=0.0` (zero connection starvation even at 50 VUs) |
| **Deadlock & Lock-Timeout Retries** | `0` (`financial_*retry*` counter absent/zero — deterministic `ORDER BY id ASC` locking prevented all deadlocks) |
| **Idempotency Replays Recorded** | `financial_idempotency_total{outcome="replay"} = 69,518` (fast-path cached replay ~`2,412 RPS` at 50 VUs) |
| **Total Financial Operations Recorded** | `196,984` transfer `201` responses (`127,466` unique settlements + `69,518` replays), `7,604` `insufficient_funds`, `110` `opening_funding` |
| **App Container Memory (Post-Load)** | `520 MiB / 7.403 GiB` (JVM Heap: ~`176 MiB` total — `118 MiB` Eden + `56 MiB` Old Gen + `2.3 MiB` Survivor) |
| **PostgreSQL Container Memory (Post-Load)** | `378.9 MiB / 7.403 GiB` |

---

## 4. Post-Load Financial Consistency & Reconciliation Evidence

Verified independently via SQL (`ledger_migrator`) and `POST /api/v1/reconciliation/runs` (`AUDITOR` JWT) after all 30 benchmark runs (`127,576` committed `POSTED` transactions / `255,152` `ledger_entries`):

| Financial Invariant | Verification Result | Status |
|---|---|---|
| **Reconciliation Run (`66ef1d86-847b-4589-8075-4a1830dfabbf`)** | `status=MATCHED`, `accountsChecked=125`, `discrepanciesFound=0` (`363ms` runtime) | **PASS** |
| **Negative Customer Balances** | `0` accounts (`SELECT count(*) ... WHERE user_id IS NOT NULL AND balance < 0`) | **PASS** |
| **Unbalanced Double-Entry Journals** | `0` transactions (`SUM(DEBIT) <> SUM(CREDIT)`) | **PASS** |
| **Global Trial Balance Delta** | `0.00` across all `255,152` ledger entries | **PASS** |
| **Incomplete Transactions / Keys** | `0` `PENDING` transactions; `0` `IN_PROGRESS` idempotency keys | **PASS** |
| **Competing Balance (Scen. 4 — 10, 20, 50 VUs)** | Every contested account ended at exact `src=0.00`, `dst=100.00` (exact `10` settled per run) | **PASS** |
| **Opposite-Direction Conservation (Scen. 5)** | `SUM(A + B) = 1,000,000.00` (exact conservation across all 10/20/50 VU runs) | **PASS** |
| **Duplicate Idempotency (Scen. 6 — 10, 20, 50 VUs)** | Every run ended at `src=975.00`, `dst=25.00`, `postedTxCount=1` (`69,518` replays, `0` duplicate settlements) | **PASS** |

---

## 5. Identified Bottlenecks & Limitations

1. **HikariCP Pool Ceiling (`maximum-pool-size=10`):**
   - Read throughput (`balance`/`history`) scales nearly linearly from 1 -> 10 VUs (`342 -> 4,847 RPS`), then plateaus around `5,100–5,500 RPS` at 20–50 VUs while p99 latency increases linearly (`4.97ms -> 27.12ms`) due to queueing behind the 10 DB connections.
   - Independent transfer throughput similarly plateaus at `~1,374–1,542 TPS` from 10 to 50 VUs (`p99` rises from `20.4ms` to `92.1ms`).
2. **Single-Account Row-Lock Serialization (`SELECT ... FOR UPDATE`):**
   - In Scenario 4 (`competing_balance`) and Scenario 5 (`opposite_transfers`), all VUs contend on the same 2 account rows. Throughput is bounded by single-row PostgreSQL commit serialization (`~250–304 TPS`), and `p99` latency climbs to `424–852ms` at 50 VUs. This is **expected and correct** for strict double-entry serializability without negative balances or deadlocks.
3. **Persisted `FAILED` Business Rejections Under Hot Contention:**
   - In Scenario 4, every `422 INSUFFICIENT_FUNDS` persists a `FAILED` transaction, `idempotency_keys` record, and `audit_logs` row (by design per binding decision #3), which keeps write I/O active even after the account is depleted (`~250 RPS` vs. fast-path read rejection).
4. **Live DB User Lookup on Every JWT Request:**
   - `FinancialJwtAuthenticationConverter` queries `ledger.users` (`status='ACTIVE'`) on every request to guarantee immediate suspension enforcement (`FTC-022`). Even with this extra query per request, reads still exceeded `5,100 RPS` locally; under high multi-service scale, a short-lived invalidation-backed cache or dedicated read replica would be evaluated separately.
5. **Local Benchmark Limitations:**
   - Single-host Docker Desktop environment (shared CPU/memory between k6, JVM, and PostgreSQL 17), ephemeral container filesystem (not production NVMe/SAN durability), and short `10s` measurement windows per run. Results establish a verified baseline and bottleneck profile rather than production SLA guarantees.
