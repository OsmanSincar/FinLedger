# FinLedger 1.0.0 validation

The release remediation passed all 112 Maven tests with zero failures, errors and skips. All 26 independent financial FTC cases executed. See the [performance evidence](PERFORMANCE_REPORT.md) and the [installation and authentication steps](../README.md).

## TASK-004A validation

Maven Wrapper clean verify passed 101 of 103 discovered cases. Two independent QA cases require JWT integration and remain disabled. SEC-DEFECT-01 passed the independent drift test and the exact ACL, history and failure regressions. See the [security and monitoring guide](SECURITY_OBSERVABILITY.md).

## TASK-002B validation on 2026-12-16

Maven Wrapper clean verify passed 67 tests with zero failures, errors or skips on the financial branch based on 61d06cd. This includes 34 infrastructure and 33 financial cases on disposable PostgreSQL 17. The [coverage matrix](FINANCIAL_CORE.md) distinguishes service tests from pending JWT and HTTP integration. Independent QA at 7c92f78 still requires fixture alignment. No development database migration or merge was performed.

## TASK-001D-R1 validation on 2026-12-15

Java 21.0.9, Maven Wrapper 3.10.2, Spring Boot 4.2.0, PostgreSQL 17.12 and Docker Engine 29.10.1. Reproduction steps are in the [README](../README.md).

| Check | Result |
| --- | --- |
| Wrapper clean verify | 31 passed, zero failures, errors or skips. Original 12 plus 19 privilege and upgrade checks. |
| Testcontainers | Fresh and repeated provisioning, successful migration, preserved legacy history and application startup as ledger_runtime. |
| PostgreSQL denials | 17 statements returned 42501, including SET ROLE, DDL, trigger disabling, TRUNCATE and history access. |
| Outage | HTTP 503 DOWN followed by 200 UP without restarting Java. |
| Development volume | Same PostgreSQL container and finledger_postgres_data volume. V1 checksum 1160129754, installed_on 2026-12-15 17:50:04.587395, one successful row before and after. |
| Compose | Migration exited 0. Both services healthy. App UID 100. Ten ledger_runtime connections observed. Only RUNTIME_PASSWORD in app credential keys. |
| HTTP | Local and container health UP, original four system fields, container /actuator/env returned 403. |

The baseline excludes unapproved financial design work. No remote execution or push. See [security limitations](ARCHITECTURE.md).
