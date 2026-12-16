<#
.SYNOPSIS
    Reproducible isolated performance & load benchmark runner for FinLedger (TASK-005).
    Uses disposable PostgreSQL 17, standard FinLedger Docker image, real RS256 JWT auth,
    authenticated Prometheus metrics scraping, and grafana/k6.
    Never modifies any development database or volume.
#>
param(
    [string]$ImageTag = "finledger-perf:dfe2305",
    [int]$WarmupSeconds = 5,
    [int]$MeasureSeconds = 12
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$ResultsDir = Join-Path $PSScriptRoot "results"
$TempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("finledger-perf-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Force -Path $ResultsDir | Out-Null
New-Item -ItemType Directory -Force -Path $TempDir | Out-Null
$FixturesDir = Join-Path $TempDir "fixtures"
$SecretsDir = Join-Path $TempDir "secrets"
New-Item -ItemType Directory -Force -Path $FixturesDir, $SecretsDir | Out-Null

$NetName = "finledger-perf-net"
$PgName = "finledger-perf-pg"
$AppName = "finledger-perf-app"

# Ephemeral runtime passwords (never committed)
$BootstrapPwd = "PerfBoot-" + [guid]::NewGuid().ToString("N")
$MigratorPwd  = "PerfMigr-" + [guid]::NewGuid().ToString("N")
$RuntimePwd   = "PerfRunt-" + [guid]::NewGuid().ToString("N")
$PromPwd      = "PerfProm-" + [guid]::NewGuid().ToString("N") + "99"
$DemoUserPwd  = "PerfUser!2026"

function Cleanup {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    Write-Host "`n[Cleanup] Removing disposable benchmark containers, network, and temp secrets..."
    cmd /c "docker rm -f $AppName $PgName >nul 2>&1"
    cmd /c "docker network rm $NetName >nul 2>&1"
    Remove-Item -Recurse -Force $TempDir -ErrorAction SilentlyContinue
    $ErrorActionPreference = $prev
}

try {
    # 1. Generate ephemeral RSA-2048 keypair (X.509 SPKI public + PKCS#8 private) via Java 21
    $KeygenJava = Join-Path $TempDir "Keygen.java"
    [System.IO.File]::WriteAllText($KeygenJava, @"
import java.security.*;
import java.util.Base64;
public class Keygen {
    public static void main(String[] args) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        System.out.println(Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()));
        System.out.println(Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()));
    }
}
"@, [System.Text.UTF8Encoding]::new($false))
    $keyLines = @(java $KeygenJava)
    $pubB64 = $keyLines[0].Trim()
    $privB64 = $keyLines[1].Trim()
    $PromPwdFile = Join-Path $SecretsDir "prometheus.pwd"
    [System.IO.File]::WriteAllText($PromPwdFile, $PromPwd, [System.Text.UTF8Encoding]::new($false))

    cmd /c "docker rm -f $AppName $PgName >nul 2>&1"
    cmd /c "docker network rm $NetName >nul 2>&1"
    docker network create $NetName | Out-Null

    Write-Host "[1/6] Starting disposable PostgreSQL 17..."
    docker run -d --rm --name $PgName --network $NetName `
        -e POSTGRES_DB=finledger_perf `
        -e POSTGRES_USER=finledger `
        -e POSTGRES_PASSWORD=$BootstrapPwd `
        -e PGPASSWORD=$BootstrapPwd `
        -e MIGRATION_PASSWORD=$MigratorPwd `
        -e RUNTIME_PASSWORD=$RuntimePwd `
        -v "${RepoRoot}/ops/provision.sql:/provision.sql:ro" `
        postgres:17 | Out-Null

    for ($i = 0; $i -lt 30; $i++) {
        cmd /c "docker exec $PgName pg_isready -U finledger -d finledger_perf >nul 2>&1"
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }

    Write-Host "[2/6] Provisioning roles/schema and running Flyway migrations..."
    docker exec $PgName psql -X -U finledger -d finledger_perf -f /provision.sql | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "ops/provision.sql failed" }

    docker run --rm --network $NetName `
        -e POSTGRES_DB=finledger_perf `
        -e MIGRATION_DB_URL=jdbc:postgresql://${PgName}:5432/finledger_perf `
        -e MIGRATION_PASSWORD=$MigratorPwd `
        $ImageTag migrate | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Flyway migration failed" }

    # Capture PostgreSQL configuration
    $PgConfig = docker exec $PgName psql -X -t -A -U finledger -d finledger_perf -c `
        "SELECT version() || '|' || current_setting('max_connections') || '|' || current_setting('shared_buffers') || '|' || current_setting('work_mem');"

    Write-Host "[3/6] Starting isolated FinLedger application container (container,monitoring profiles)..."
    docker run -d --rm --name $AppName --network $NetName -p 127.0.0.1:18080:8080 `
        -e SPRING_PROFILES_ACTIVE=container,monitoring `
        -e POSTGRES_DB=finledger_perf `
        -e SPRING_DATASOURCE_URL=jdbc:postgresql://${PgName}:5432/finledger_perf `
        -e RUNTIME_PASSWORD=$RuntimePwd `
        -e JWT_ISSUER=finledger-perf `
        -e JWT_AUDIENCE=finledger-perf-api `
        -e JWT_PUBLIC_KEY=$pubB64 `
        -e JWT_PRIVATE_KEY=$privB64 `
        -e JWT_ACCESS_TOKEN_TTL=PT2H `
        -e FINLEDGER_MONITORING_PASSWORD_FILE=/run/secrets/prometheus.pwd `
        -v "${PromPwdFile}:/run/secrets/prometheus.pwd:ro" `
        $ImageTag | Out-Null

    for ($i = 0; $i -lt 45; $i++) {
        try {
            $h = Invoke-RestMethod -Uri "http://127.0.0.1:18080/actuator/health" -TimeoutSec 2
            if ($h.status -eq "UP") { break }
        } catch {}
        Start-Sleep -Seconds 1
    }
    Write-Host "    App is UP on http://127.0.0.1:18080"

    Write-Host "[4/6] Seeding users, accounts, balances, and real RS256 JWTs outside timed workload..."
    docker exec $PgName psql -X -U finledger -d finledger_perf -c "CREATE EXTENSION IF NOT EXISTS pgcrypto;" | Out-Null
    $BcryptHash = (docker exec $PgName psql -X -t -A -U finledger -d finledger_perf -c "SELECT crypt('$DemoUserPwd', gen_salt('bf', 10));").Trim()
    if (-not $BcryptHash.StartsWith('$2')) { throw "Unexpected BCrypt hash format" }

    function Invoke-Api {
        param($Method, $Path, $Jwt, $Body, $IdemKey)
        $headers = @{ "Content-Type" = "application/json" }
        if ($Jwt) { $headers["Authorization"] = "Bearer $Jwt" }
        if ($IdemKey) { $headers["Idempotency-Key"] = $IdemKey }
        if ($Body) {
            return Invoke-RestMethod -Method $Method -Uri ("http://127.0.0.1:18080" + $Path) -Headers $headers -Body ($Body | ConvertTo-Json -Depth 5 -Compress)
        } else {
            return Invoke-RestMethod -Method $Method -Uri ("http://127.0.0.1:18080" + $Path) -Headers $headers
        }
    }

    function New-SeedUser($Email, $Role) {
        $sql = "INSERT INTO ledger.users(email, full_name, password_hash, role, status) VALUES ('$Email', 'Perf $Role', '$BcryptHash', '$Role', 'ACTIVE') RETURNING id;"
        $id = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c $sql).Trim()
        $tok = (Invoke-Api -Method POST -Path "/api/v1/auth/login" -Body @{ email = $Email; password = $DemoUserPwd }).accessToken
        return @{ id = $id; email = $Email; jwt = $tok }
    }

    function New-FundedAccount($AdminJwt, $UserJwt, $AmountStr) {
        $acctId = (Invoke-Api -Method POST -Path "/api/v1/accounts" -Jwt $UserJwt -Body @{ type = "CUSTOMER_CHECKING"; currency = "USD" }).id
        if ($AmountStr -ne "0.00") {
            Invoke-Api -Method POST -Path "/api/v1/accounts/$acctId/opening-funding" -Jwt $AdminJwt -IdemKey ("SEED-" + $acctId) `
                -Body @{ amount = $AmountStr; currency = "USD"; description = "perf-seed" } | Out-Null
        }
        return $acctId
    }

    $admin = New-SeedUser "perf-admin@finledger.local" "ADMIN"
    $auditor = New-SeedUser "perf-auditor@finledger.local" "AUDITOR"

    # 50 disjoint independent transfer pairs (100 customer accounts, each funded with 500,000.00 USD)
    $independentPairs = @()
    for ($p = 0; $p -lt 50; $p++) {
        $uSrc = New-SeedUser "perf-src-$p@finledger.local" "CUSTOMER"
        $uDst = New-SeedUser "perf-dst-$p@finledger.local" "CUSTOMER"
        $aSrc = New-FundedAccount $admin.jwt $uSrc.jwt "500000.00"
        $aDst = New-FundedAccount $admin.jwt $uDst.jwt "1000.00"
        $independentPairs += @{ srcAccountId = $aSrc; dstAccountId = $aDst; srcJwt = $uSrc.jwt }
    }

    # History account with 40 pre-seeded transactions
    $uHist1 = New-SeedUser "perf-hist1@finledger.local" "CUSTOMER"
    $uHist2 = New-SeedUser "perf-hist2@finledger.local" "CUSTOMER"
    $aHist1 = New-FundedAccount $admin.jwt $uHist1.jwt "10000.00"
    $aHist2 = New-FundedAccount $admin.jwt $uHist2.jwt "1000.00"
    for ($t = 0; $t -lt 40; $t++) {
        Invoke-Api -Method POST -Path "/api/v1/transfers" -Jwt $uHist1.jwt -IdemKey ("HIST-SEED-$t") `
            -Body @{ sourceAccountId = $aHist1; destinationAccountId = $aHist2; money = @{ amount = "1.00"; currency = "USD"; description = "hist-$t" } } | Out-Null
    }

    # Opposite-direction transfer pair (adequately funded on both sides)
    $uOppA = New-SeedUser "perf-oppa@finledger.local" "CUSTOMER"
    $uOppB = New-SeedUser "perf-oppb@finledger.local" "CUSTOMER"
    $aOppA = New-FundedAccount $admin.jwt $uOppA.jwt "500000.00"
    $aOppB = New-FundedAccount $admin.jwt $uOppB.jwt "500000.00"

    # Dedicated contested accounts (100.00 USD each -> exact 10x 10.00 transfers succeed, rest 422!)
    $competingMap = @{}
    foreach ($runKey in @("competing_balance_vu10", "competing_balance_vu20", "competing_balance_vu50")) {
        $uC1 = New-SeedUser "perf-c1-$runKey@finledger.local" "CUSTOMER"
        $uC2 = New-SeedUser "perf-c2-$runKey@finledger.local" "CUSTOMER"
        $aC1 = New-FundedAccount $admin.jwt $uC1.jwt "100.00"
        $aC2 = New-FundedAccount $admin.jwt $uC2.jwt "0.00"
        $competingMap[$runKey] = @{ srcAccountId = $aC1; dstAccountId = $aC2; srcJwt = $uC1.jwt }
    }

    # Dedicated duplicate idempotency accounts (1000.00 USD each -> exact 1x 25.00 transfer settles!)
    $duplicateMap = @{}
    foreach ($runKey in @("duplicate_idempotent_vu10", "duplicate_idempotent_vu20", "duplicate_idempotent_vu50")) {
        $uD1 = New-SeedUser "perf-d1-$runKey@finledger.local" "CUSTOMER"
        $uD2 = New-SeedUser "perf-d2-$runKey@finledger.local" "CUSTOMER"
        $aD1 = New-FundedAccount $admin.jwt $uD1.jwt "1000.00"
        $aD2 = New-FundedAccount $admin.jwt $uD2.jwt "0.00"
        $duplicateMap[$runKey] = @{ srcAccountId = $aD1; dstAccountId = $aD2; srcJwt = $uD1.jwt }
    }

    $fixtureObj = @{
        independentPairs = $independentPairs
        historyAccount   = @{ accountId = $aHist1; jwt = $uHist1.jwt }
        opposite         = @{ accountA = $aOppA; accountB = $aOppB; jwtA = $uOppA.jwt; jwtB = $uOppB.jwt }
        competing        = $competingMap
        duplicate        = $duplicateMap
    }
    $FixtureFile = Join-Path $FixturesDir "fixture.json"
    [System.IO.File]::WriteAllText($FixtureFile, ($fixtureObj | ConvertTo-Json -Depth 6), [System.Text.UTF8Encoding]::new($false))
    Write-Host "    Fixture seeded cleanly."

    # Helper to scrape authenticated Prometheus metrics + docker stats
    function Get-SystemMetrics {
        $pair = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("prometheus:$PromPwd"))
        $promText = Invoke-RestMethod -Uri "http://127.0.0.1:18080/actuator/prometheus" -Headers @{ Authorization = "Basic $pair" }
        $statsApp = (docker stats --no-stream --format "{{.CPUPerc}}|{{.MemUsage}}" $AppName).Trim()
        $statsPg  = (docker stats --no-stream --format "{{.CPUPerc}}|{{.MemUsage}}" $PgName).Trim()
        $extract = {
            param($pattern)
            $m = [regex]::Matches($promText, $pattern, [System.Text.RegularExpressions.RegexOptions]::Multiline)
            if ($m.Count -gt 0) { return ($m | ForEach-Object { $_.Value.Trim() }) -join "; " }
            return "none"
        }
        return @{
            appDockerStats = $statsApp
            pgDockerStats  = $statsPg
            hikariActive   = (& $extract "^hikaricp_connections_active.*$")
            hikariPending  = (& $extract "^hikaricp_connections_pending.*$")
            hikariMax      = (& $extract "^hikaricp_connections_max.*$")
            hikariTimeout  = (& $extract "^hikaricp_connections_timeout_total.*$")
            jvmMemoryUsed  = (& $extract "^jvm_memory_used_bytes\{area=""heap"".*$")
            finRetries     = (& $extract "^financial_.*retry.*$|^financial_.*$")
        }
    }

    Write-Host "[5/6] Running all 7 k6 benchmark scenarios..."
    $Runs = @(
        @{ scenario = "balance";               vus = 1;  id = "balance_vu1" },
        @{ scenario = "balance";               vus = 5;  id = "balance_vu5" },
        @{ scenario = "balance";               vus = 10; id = "balance_vu10" },
        @{ scenario = "balance";               vus = 20; id = "balance_vu20" },
        @{ scenario = "balance";               vus = 50; id = "balance_vu50" },
        @{ scenario = "history";               vus = 1;  id = "history_vu1" },
        @{ scenario = "history";               vus = 5;  id = "history_vu5" },
        @{ scenario = "history";               vus = 10; id = "history_vu10" },
        @{ scenario = "history";               vus = 20; id = "history_vu20" },
        @{ scenario = "history";               vus = 50; id = "history_vu50" },
        @{ scenario = "independent_transfers"; vus = 1;  id = "independent_transfers_vu1" },
        @{ scenario = "independent_transfers"; vus = 5;  id = "independent_transfers_vu5" },
        @{ scenario = "independent_transfers"; vus = 10; id = "independent_transfers_vu10" },
        @{ scenario = "independent_transfers"; vus = 20; id = "independent_transfers_vu20_r1" },
        @{ scenario = "independent_transfers"; vus = 20; id = "independent_transfers_vu20_r2" },
        @{ scenario = "independent_transfers"; vus = 50; id = "independent_transfers_vu50" },
        @{ scenario = "competing_balance";     vus = 10; id = "competing_balance_vu10" },
        @{ scenario = "competing_balance";     vus = 20; id = "competing_balance_vu20" },
        @{ scenario = "competing_balance";     vus = 50; id = "competing_balance_vu50" },
        @{ scenario = "opposite_transfers";    vus = 10; id = "opposite_transfers_vu10" },
        @{ scenario = "opposite_transfers";    vus = 20; id = "opposite_transfers_vu20" },
        @{ scenario = "opposite_transfers";    vus = 50; id = "opposite_transfers_vu50" },
        @{ scenario = "duplicate_idempotent";  vus = 10; id = "duplicate_idempotent_vu10" },
        @{ scenario = "duplicate_idempotent";  vus = 20; id = "duplicate_idempotent_vu20" },
        @{ scenario = "duplicate_idempotent";  vus = 50; id = "duplicate_idempotent_vu50" },
        @{ scenario = "mixed";                 vus = 5;  id = "mixed_vu5" },
        @{ scenario = "mixed";                 vus = 10; id = "mixed_vu10" },
        @{ scenario = "mixed";                 vus = 20; id = "mixed_vu20_r1" },
        @{ scenario = "mixed";                 vus = 20; id = "mixed_vu20_r2" },
        @{ scenario = "mixed";                 vus = 50; id = "mixed_vu50" }
    )

    $AllResults = @()
    foreach ($r in $Runs) {
        $runId = $r.id
        Write-Host "  -> Running $runId (scenario=$($r.scenario), vus=$($r.vus))..."
        docker run --rm --network $NetName `
            -e BASE_URL="http://${AppName}:8080" `
            -e SCENARIO=$($r.scenario) `
            -e VUS=$($r.vus) `
            -e WARMUP_SECONDS=$WarmupSeconds `
            -e MEASURE_SECONDS=$MeasureSeconds `
            -e RUN_ID=$runId `
            -e SHARED_KEY="K-DUP-$runId" `
            -v "${PSScriptRoot}/k6/benchmark.js:/script/benchmark.js:ro" `
            -v "${FixturesDir}:/fixtures:ro" `
            -v "${ResultsDir}:/results" `
            grafana/k6:latest run --quiet /script/benchmark.js

        $resJson = Get-Content (Join-Path $ResultsDir "$runId.json") -Raw | ConvertFrom-Json
        $sys = Get-SystemMetrics
        $resJson | Add-Member -NotePropertyName "systemSnapshot" -NotePropertyValue $sys
        $AllResults += $resJson
    }

    Write-Host "[6/6] Running post-load financial consistency & reconciliation verification..."
    $reconRun = Invoke-Api -Method POST -Path "/api/v1/reconciliation/runs" -Jwt $auditor.jwt

    $negCount = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM ledger.accounts WHERE user_id IS NOT NULL AND balance < 0;").Trim()
    $pendingTx = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM ledger.financial_transactions WHERE status = 'PENDING';").Trim()
    $inProgKeys = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM ledger.idempotency_keys WHERE status = 'IN_PROGRESS';").Trim()
    $unbalancedTx = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM (SELECT transaction_id FROM ledger.ledger_entries GROUP BY transaction_id HAVING SUM(CASE WHEN direction='DEBIT' THEN amount ELSE 0 END) <> SUM(CASE WHEN direction='CREDIT' THEN amount ELSE 0 END)) x;").Trim()
    $trialDelta = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT COALESCE(SUM(CASE WHEN direction='DEBIT' THEN amount ELSE -amount END), 0) FROM ledger.ledger_entries;").Trim()
    $totalPosted = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM ledger.financial_transactions WHERE status = 'POSTED';").Trim()
    $totalFailed = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT count(*) FROM ledger.financial_transactions WHERE status = 'FAILED';").Trim()

    # Verify competing_balance exact settlement (each contested account started at 100.00 -> must end at 0.00, destination 100.00)
    $competingChecks = @{}
    foreach ($k in $competingMap.Keys) {
        $srcBal = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
            "SELECT balance FROM ledger.accounts WHERE id = '$($competingMap[$k].srcAccountId)';").Trim()
        $dstBal = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
            "SELECT balance FROM ledger.accounts WHERE id = '$($competingMap[$k].dstAccountId)';").Trim()
        $competingChecks[$k] = @{ srcBalance = $srcBal; dstBalance = $dstBal }
    }

    # Verify duplicate_idempotent exact single settlement (each started at 1000.00 -> must end at 975.00, dst 25.00, 1 POSTED tx)
    $duplicateChecks = @{}
    foreach ($k in $duplicateMap.Keys) {
        $srcBal = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
            "SELECT balance FROM ledger.accounts WHERE id = '$($duplicateMap[$k].srcAccountId)';").Trim()
        $dstBal = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
            "SELECT balance FROM ledger.accounts WHERE id = '$($duplicateMap[$k].dstAccountId)';").Trim()
        $txCnt = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
            "SELECT count(*) FROM ledger.financial_transactions WHERE source_account_id = '$($duplicateMap[$k].srcAccountId)' AND status = 'POSTED';").Trim()
        $duplicateChecks[$k] = @{ srcBalance = $srcBal; dstBalance = $dstBal; postedTxCount = [int]$txCnt }
    }

    # Verify opposite_transfers balance conservation (500000 + 500000 == 1000000.00)
    $oppSum = (docker exec -e PGPASSWORD=$MigratorPwd $PgName psql -X -t -A -U ledger_migrator -d finledger_perf -c `
        "SELECT SUM(balance) FROM ledger.accounts WHERE id IN ('$aOppA', '$aOppB');").Trim()

    $finalPrometheus = Get-SystemMetrics

    $verification = @{
        postgresConfig          = $PgConfig
        reconciliation          = $reconRun
        negativeCustomerCount   = [int]$negCount
        pendingTransactionCount = [int]$pendingTx
        inProgressKeyCount      = [int]$inProgKeys
        unbalancedJournalCount  = [int]$unbalancedTx
        globalTrialBalanceDelta = $trialDelta
        totalPostedTransactions = [int]$totalPosted
        totalFailedTransactions = [int]$totalFailed
        oppositeBalanceSum      = $oppSum
        competingChecks         = $competingChecks
        duplicateChecks         = $duplicateChecks
        finalSystemMetrics      = $finalPrometheus
    }

    [System.IO.File]::WriteAllText((Join-Path $ResultsDir "raw_results.json"), ($AllResults | ConvertTo-Json -Depth 6), [System.Text.UTF8Encoding]::new($false))
    [System.IO.File]::WriteAllText((Join-Path $ResultsDir "financial_verification.json"), ($verification | ConvertTo-Json -Depth 6), [System.Text.UTF8Encoding]::new($false))

    # Remove per-run intermediate files now consolidated into raw_results.json
    foreach ($r in $Runs) {
        Remove-Item (Join-Path $ResultsDir "$($r.id).json") -ErrorAction SilentlyContinue
    }

    Write-Host "`n[DONE] Benchmarks & financial verification complete!"
    Write-Host "Reconciliation: status=$($reconRun.status), checked=$($reconRun.accountsChecked), discrepancies=$($reconRun.discrepanciesFound)"
    Write-Host "Negative balances=$negCount, Pending TX=$pendingTx, Unbalanced=$unbalancedTx, TrialDelta=$trialDelta"
} finally {
    Cleanup
}
