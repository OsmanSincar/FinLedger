# Infrastructure tasks

TASK-001A through TASK-001C and TASK-001D-1 were reported complete at handoff. TASK-001D added JPA, HikariCP, Flyway, default-deny security, profiles, real PostgreSQL tests, non-root Compose packaging and CI.

## TASK-001D-R1

- [x] INF-A01. Initialize local Git, verify exclusions, review staged infrastructure and establish the local baseline.
- [x] INF-A02. Provision three privilege boundaries and isolate Flyway from web startup.
- [x] Test fresh and upgraded databases, permission denials, outage recovery and HTTP contracts.
- [x] Verify the existing volume and migration history after upgrade.
- [ ] Independent technical review.

See [validation evidence](STATUS.md). Financial design and implementation are outside this baseline.
