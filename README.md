# FinLedger

FinLedger 1.0.0 simulates financial operations with an internal ledger and database-backed RS256 JWT authentication. It does not move real money or connect to a bank. See the [financial API](docs/FINANCIAL_API.md), [financial core](docs/FINANCIAL_CORE.md) and [optional Compose monitoring](docs/SECURITY_OBSERVABILITY.md).

Java 21 Spring Boot modular monolith with PostgreSQL 17. The setup below uses PowerShell 7, Docker Compose v2 and Linux containers.

## Credentials

Keep a private, access-restricted `.env` at the project root. Compose reads the file. Shell exports take precedence. Avoid printing resolved configuration or enabling SQL statement logging while provisioning.

| Variable | Purpose |
| --- | --- |
| POSTGRES_DB | Dedicated application database. Use a simple PostgreSQL identifier. |
| POSTGRES_USER, POSTGRES_PASSWORD | Existing cluster administrator. Use a name distinct from ledger_migrator and ledger_runtime. |
| MIGRATION_PASSWORD | Password for ledger_migrator. Used by provisioning and the one-shot migration job. |
| MIGRATION_DB_URL | Optional PostgreSQL JDBC URL for the `migrate` command (defaults to `jdbc:postgresql://postgres:5432/${POSTGRES_DB}` in Compose; set `jdbc:postgresql://127.0.0.1:5433/${POSTGRES_DB}` for local JAR migrations). |
| RUNTIME_PASSWORD | Password for ledger_runtime. The web process gets only this database secret. |
| SPRING_PROFILES_ACTIVE | Default local, container in Compose, test in the integration harness. |
| FINLEDGER_ENVIRONMENT | Public label, development locally or container in Compose. |
| FINLEDGER_VERSION | Public version, default 1.0.0. |
| JWT_ISSUER, JWT_AUDIENCE | JWT issuer and audience. Defaults are finledger and finledger-api. |
| JWT_PUBLIC_KEY, JWT_PRIVATE_KEY | Matching RSA keys in Base64 DER or PEM. The public key uses X.509 SPKI and the private key uses PKCS#8. |
| JWT_ACCESS_TOKEN_TTL | Access token lifetime. Defaults to PT15M. |

Generate three distinct strong passwords with a password manager. Base64-encoded random bytes work without Compose interpolation. Never commit the private file. Rotate service passwords by updating the file and repeating the upgrade steps. Changing the bootstrap password in the file alone does not change an initialized cluster.

## Fresh installation

Run `Copy-Item .env.example .env` only on a new checkout. Fill in all three database passwords. Generate a dedicated RSA key pair in the terminal used to run Compose. Keep the same pair across app restarts if issued tokens should remain valid. Store keys securely if you need to close the terminal. The following example uses process environment variables for local development. Docker administrators can inspect container environment variables. For file-based settings, explicitly mount the key files read-only in the app container and set the corresponding JWT_PUBLIC_KEY_LOCATION and JWT_PRIVATE_KEY_LOCATION to their in-container file URIs.

```powershell
$rsa = [System.Security.Cryptography.RSA]::Create(2048)
$env:JWT_PUBLIC_KEY = [Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())
$env:JWT_PRIVATE_KEY = [Convert]::ToBase64String($rsa.ExportPkcs8PrivateKey())
$rsa.Dispose()
$env:JWT_ISSUER = 'finledger-local'
$env:JWT_AUDIENCE = 'finledger-local-api'
```

Run these commands in order and stop on any failure.

```powershell
docker compose config --quiet
docker compose up -d --wait postgres
docker compose run --rm --no-deps -T provision
docker compose build migrate
docker compose up -d --wait app
docker compose ps -a
```

The migration service builds the shared image. Its successful exit allows Compose to launch the app. PostgreSQL and HTTP bind to host loopback on 5433 and 8080. Use `docker compose stop` to stop services. Preserve the named volume.

### Provision demo users and log in

Use this procedure only in a disposable simulation database. It creates three demo identities. Re-running it rotates their passwords. The example uses PostgreSQL pgcrypto to generate BCrypt hashes at cost 12. It keeps generated passwords in the invoking shell and passes them to the local database client. Keep PostgreSQL statement logging off during demo provisioning and restrict local Docker access.

```powershell
docker compose exec -T postgres sh -c 'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "CREATE EXTENSION IF NOT EXISTS pgcrypto"'
if ($LASTEXITCODE) { throw 'pgcrypto setup failed' }
$demoPasswords = @{}
$hashArgs = @()
$hashSql = @'
\getenv pw DEMO_PASSWORD
SELECT public.crypt(:'pw', public.gen_salt('bf', 12));
'@
foreach ($role in 'ADMIN', 'CUSTOMER', 'AUDITOR') {
    $password = [guid]::NewGuid().ToString('N')
    $demoPasswords[$role] = $password
    $hash = ($hashSql | docker compose exec -T -e "DEMO_PASSWORD=$password" postgres sh -c 'psql -X -v ON_ERROR_STOP=1 -At -U "$POSTGRES_USER" -d "$POSTGRES_DB"').Trim()
    if ($LASTEXITCODE -or !$hash.StartsWith('$2')) { throw 'BCrypt hashing failed' }
    $hashArgs += @('-e', "DEMO_${role}_PASSWORD_HASH=$hash")
}
Get-Content -Raw ops/provision_demo_users.sql | docker compose exec -T @hashArgs postgres sh -c 'psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
if ($LASTEXITCODE) { throw 'Demo provisioning failed' }
$login = @{email = 'customer@finledger.local'; password = $demoPasswords['CUSTOMER']} | ConvertTo-Json
$session = Invoke-RestMethod http://127.0.0.1:8080/api/v1/auth/login -Method Post -ContentType 'application/json' -Body $login
$bearer = @{Authorization = "Bearer $($session.accessToken)"}
```

The other demo emails are `admin@finledger.local` and `auditor@finledger.local`. Keep tokens and passwords out of logs. Verify response shape and authorization in the [API contract](docs/FINANCIAL_API.md). The login rate limiter reserves capacity per email and IP for this application instance. Limits reset on restart and are independent across replicas.

## Upgrade an existing TASK-001D volume

Keep the original directory, project name, volume and all three POSTGRES settings. Back up the database before upgrading. Add only the missing MIGRATION_PASSWORD and RUNTIME_PASSWORD entries. This procedure targets the dedicated infrastructure database with V1 history and no domain objects. Inspect any unrelated schemas, users or grants before applying it elsewhere.

```powershell
docker compose config --quiet
docker compose build migrate
docker compose up -d --wait postgres
docker compose stop app
docker compose run --rm --no-deps -T provision
docker compose up -d --wait app
```

Check each exit code before continuing. Provisioning is transactional and works on populated volumes. It moves the original public.flyway_schema_history table into ledger and transfers ownership. It does not recreate the table or edit V1. On failure inspect role collisions and ownership before retrying. Keep the volume intact.

## Run migrations and the local JAR

For subsequent migration runs on a provisioned cluster, build the image and run the dedicated job. Stop if it fails. Use this same sequence before running the local JAR. Install JDK 21. On Unix use `chmod +x mvnw` and `./mvnw` instead of `.\mvnw.cmd`.

```powershell
docker compose stop app
docker compose up -d --wait postgres
docker compose build migrate
docker compose run --rm --no-deps -T migrate
.\mvnw.cmd -B -ntp clean verify
$runtime = (docker compose config --format json | ConvertFrom-Json).services.app.environment
$env:POSTGRES_DB = $runtime.POSTGRES_DB
$env:RUNTIME_PASSWORD = $runtime.RUNTIME_PASSWORD
java -jar target/finledger-1.0.0.jar --server.address=127.0.0.1
```

Use a fresh terminal without exported administrator or migration credentials. Close it after stopping Java. The local profile connects to 127.0.0.1 port 5433. The container connects to postgres port 5432. Spring never parses the Compose file.

## Validation

Run `.\mvnw.cmd -B -ntp clean verify` with Docker running. No private file or development database is required. Testcontainers runs fresh provisioning, repeat provisioning, a legacy upgrade, real migrations, permission denials, HTTP tests and an outage simulation. Connection warnings during the outage are expected. Docker failures fail the suite.

For a running Compose stack, expect UP, the four system fields, HTTP 403, a nonzero UID and successful V1–V6. Repeat the migration job and compare the versioned timestamps and checksums. The afterMigrate callback removes privilege drift without adding history rows.

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health
Invoke-RestMethod http://127.0.0.1:8080/api/v1/system/info
curl.exe -s -o NUL -w "%{http_code}" http://127.0.0.1:8080/actuator/env
docker compose exec -T app id
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT version,success,checksum,installed_on FROM ledger.flyway_schema_history ORDER BY installed_rank"'
git check-ignore -v .env .env.local target/test.jar
git ls-files -- .env ".env.*" ":!.env.example"
```

The final command should produce no output.
