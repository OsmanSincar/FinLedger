# Architecture and security

One Spring Boot application serves MVC and Actuator on one port. The system controller returns an immutable DTO built from public configuration. The Spring Security chain permits only the two GET paths in the [contract](SPEC.md). CSRF stays enabled, all other requests fall through to denyAll, and an empty user store suppresses the generated account. No login, JWT or financial authorization is implemented. Health hides components, probe groups and details.

## PostgreSQL privilege boundaries

| Principal | Authority | Execution boundary |
| --- | --- | --- |
| POSTGRES_USER | Cluster superuser and database owner | PostgreSQL and explicit administrative provision job |
| ledger_migrator | CONNECT, owns ledger schema and migration history, manages schema objects | One-shot migrate process |
| ledger_runtime | CONNECT and ledger USAGE only, no application object grants | HikariCP in the web process |

Both service roles use NOINHERIT with no memberships, superuser, role creation, database creation, replication or RLS bypass. Neither owns the database. Provisioning revokes PUBLIC database access including TEMP, closes public schema access and restricts ledger. It removes PUBLIC and runtime grants on existing ledger tables, sequences and routines. Global and schema-specific migrator defaults withhold table, sequence and function access including default PUBLIC EXECUTE. Runtime has no history access, ownership, CREATE or TRUNCATE. No financial tables exist.

The administrator runs [provision.sql](../ops/provision.sql) explicitly for fresh and existing volumes. Its transaction rejects unexpected role memberships and ownership. Reprovisioning resets both service passwords and clears application object grants. Review that behavior before adding future per-object permissions. Grant only reviewed operations on named objects. Keep history private.

## Lifecycle

Compose waits for PostgreSQL. The shared non-root image runs in migration mode with a single argument, migrate. That branch runs Flyway directly and exits before starting Spring. Flyway validates versioned scripts in db/migration, disallows automatic baselines and clean, and requires a pre-created schema. V1 is unchanged. Compose gates HTTP startup on a successful exit. The web process disables Spring Flyway, SQL initialization and Open Session in View. Hibernate validates mappings. HikariCP uses ledger with up to ten connections, a five-second acquisition timeout and one-second validation timeout. Docker checks aggregate health every ten seconds.

The test harness uses disposable PostgreSQL instances and the same provisioning script and migration entry point. It creates a trigger-protected probe only in tests. Permission checks require SQLSTATE 42501 and roll back each transaction. The outage test blocks new connections and terminates existing sessions in ledger_test, restores access in a finally block and checks the same HTTP server. CI runs wrapper verification before building the image.

## Limits

This setup assumes a dedicated development cluster. Roles are cluster-wide and database grants are scoped to the target database. Review other databases and host authentication separately. The trusted provisioning job sees all three secrets. Docker administrators can inspect container environment variables, including those of stopped jobs. Protect the private file, Docker access and database logs. Use managed secrets, protected transport and dedicated deployment credentials in production. Local JAR startup requires the operator to run migrations separately. No remote CI result is claimed.
