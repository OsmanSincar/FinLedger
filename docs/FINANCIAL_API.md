# Financial REST API

The [OpenAPI 3.1 contract](financial-openapi.json) defines the 14 financial operations and the login endpoint. All routes use /api/v1. This API serves simulated balances only.

Amounts are JSON strings with up to two significant fractional places. Additional trailing zeros are accepted, and responses always use exactly two decimal places. TRY, USD and EUR are supported. Transfer requests wrap the amount, currency and optional description in the money object. Account and transaction responses exclude identity fields, password hashes, database role information and raw audit metadata. Reconciliation returns run summaries without raw discrepancy payloads.

Use Idempotency-Key on opening funding, deposits, withdrawals, transfers and reversals. Successful replays return the same receipt and Location. Valid business failures can replay the same 422 and transaction ID. Reusing a scoped key with a different payload returns 409. Account creation, account state changes and reconciliation runs do not use posting idempotency. Retry a temporarily unavailable posting with the same key. Lists default to 20 results, accept limits from 1 to 99 and offsets from 0 to 100000, and return hasMore. Concurrent inserts can shift offset pages.

Customers can create accounts, read their account activity and transfer from accounts they own. An involved customer can read a settled transaction. Customers see 404 for transactions outside their scope. Balance and history preserve the core ownership denial behavior. Administrators can change account state, fund, withdraw and reverse. Administrators and auditors can read financial records and execute reconciliation, following the core policy. Database user status and ownership checks still apply.

## Authentication

Provision users and matching RSA keys using the [installation guide](../README.md). Send login credentials as JSON.

```http
POST /api/v1/auth/login HTTP/1.1
Content-Type: application/json

{"email":"customer@finledger.local","password":"<generated demo password>"}
```

The successful response is HTTP 200 with Cache-Control set to no-store. The default expiry is 900 seconds.

```json
{"accessToken":"<signed RS256 token>","tokenType":"Bearer","expiresInSeconds":900}
```

Send `Authorization: Bearer <accessToken>` on financial requests. The server verifies signature, issuer, audience and expiry, derives the actor from the verified subject, then reads the current active identity and role from PostgreSQL. Role claims alone grant no access. Financial endpoints return 401 for missing or invalid credentials and 403 for denied operations.

Login returns 400 for invalid request input, 401 for rejected credentials and 429 with Retry-After when admission is blocked. Failed and in-flight attempts use the per-email and per-IP budget. The current process permits at most five per email and ten per IP within the 60-second budget. Rate state is bounded and local to one application instance.
