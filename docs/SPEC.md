# Infrastructure contract

The HTTP interface permits two anonymous GET requests.

| Path | Expected response |
| --- | --- |
| /api/v1/system/info | HTTP 200 with the four string fields below |
| /actuator/health | HTTP 200 with `{"status":"UP"}` when healthy. Database unavailability after startup yields HTTP 503 with `{"status":"DOWN"}`. |

Default local system response

```json
{"name":"FinLedger","version":"0.0.1","status":"RUNNING","environment":"development"}
```

RUNNING reports that the process can answer. Use health for database availability. Public values must contain no credentials or internal connection details. Other normal paths and methods receive HTTP 403. Actuator discovery, health subpaths, environment, configuration and heap dumps are outside the allowlist.

A database is required at boot. The migration job initializes the provisioned ledger schema, records V1–V6, validates applied migrations and reapplies financial permissions. Compose requires successful migration before starting the web service. An existing nonempty application schema without history requires explicit review. The [financial services](FINANCIAL_CORE.md) are internal only.
