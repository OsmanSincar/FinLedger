# Financial REST API

The [OpenAPI 3.1 contract](financial-openapi.json) defines the 14 operations, schemas, roles and HTTP responses. All routes use /api/v1. This is a simulation.

Amounts are JSON strings with up to two significant fractional places. Additional trailing zeros are accepted, and responses always use exactly two decimal places. TRY, USD and EUR are supported. Transfer requests wrap the amount, currency and optional description in the money object. Account and transaction responses exclude identity fields, password hashes, database role information and raw audit metadata. Reconciliation returns run summaries without raw discrepancy payloads.

Use Idempotency-Key on opening funding, deposits, withdrawals, transfers and reversals. Successful replays return the same receipt and Location. Valid business failures can replay the same 422 and transaction ID. Reusing a scoped key with a different payload returns 409. Account creation, account state changes and reconciliation runs do not use posting idempotency. Retry a temporarily unavailable posting with the same key. Lists default to 20 results, accept limits from 1 to 99 and offsets from 0 to 100000, and return hasMore. Concurrent inserts can shift offset pages.

Customers can create accounts, read their account activity and transfer from accounts they own. An involved customer can read a settled transaction. Customers see 404 for transactions outside their scope. Balance and history preserve the core ownership denial behavior. Administrators can change account state, fund, withdraw and reverse. Administrators and auditors can read financial records and execute reconciliation, following the core policy. Database user status and ownership checks still apply.

## JWT integration

The current filter chain returns a structured 401 on financial paths and requires the integrated JWT chain before serving these routes. Integrate with Antigravity's TASK-003A resource server. Replace DisabledFinancialRoutes with explicit authenticated matchers for these financial paths and preserve the default-deny policy for other routes. Retain method authorization and the existing database checks. Keep one EnableMethodSecurity configuration in the result.

Register a CurrentPrincipal bean that reads the verified AuthenticatedPrincipal from the authenticated SecurityContext and returns its userId. Accept only the JWT branch's typed authentication. The converter must expose ROLE_CUSTOMER, ROLE_ADMIN and ROLE_AUDITOR to Spring method security. Use the security error writer for consistent 401 and 403 responses from the filter chain. Client bodies and headers provide no identity or role inputs. Verify missing, invalid, expired and valid bearer credentials and ownership using signed tokens before enabling the API.

The controller tests use internal fixture principals and the actual PostgreSQL financial services. The server test exercises the disabled routes. JWT authorization and token validation remain integration work.
