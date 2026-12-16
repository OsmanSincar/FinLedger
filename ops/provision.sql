\set ON_ERROR_STOP on
\set VERBOSITY terse
\getenv runtime RUNTIME_PASSWORD
\getenv migrator MIGRATION_PASSWORD
\getenv bootstrap PGPASSWORD
SELECT current_database() AS db,
       length(:'runtime') > 0 AND length(:'migrator') > 0
       AND :'runtime' <> :'migrator' AND :'bootstrap' NOT IN (:'runtime', :'migrator') AS distinct_passwords
\gset
\if :distinct_passwords
\else
    DO $$ BEGIN RAISE EXCEPTION 'Provide three distinct nonempty passwords'; END $$;
\endif

BEGIN;
SET LOCAL password_encryption = 'scram-sha-256';
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname IN ('ledger_migrator','ledger_runtime'))
       AND to_regnamespace('ledger') IS NULL THEN
        CREATE ROLE ledger_migrator LOGIN NOINHERIT;
        CREATE ROLE ledger_runtime LOGIN NOINHERIT;
        CREATE SCHEMA ledger AUTHORIZATION ledger_migrator;
    ELSIF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname = 'ledger'
                      AND nspowner = 'ledger_migrator'::regrole)
          OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledger_runtime') THEN
        RAISE EXCEPTION 'Unexpected role or schema collision';
    END IF;

    IF EXISTS (SELECT FROM pg_roles r WHERE rolname IN ('ledger_migrator','ledger_runtime')
               AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls
                    OR EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid)
                    OR EXISTS (SELECT FROM pg_database WHERE datdba = r.oid)))
       OR EXISTS (SELECT FROM pg_namespace WHERE nspowner = 'ledger_runtime'::regrole)
       OR EXISTS (SELECT FROM pg_class WHERE relowner = 'ledger_runtime'::regrole) THEN
        RAISE EXCEPTION 'Unexpected ownership, privileged role or membership';
    END IF;

    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        ALTER TABLE public.flyway_schema_history SET SCHEMA ledger;
        ALTER TABLE ledger.flyway_schema_history OWNER TO ledger_migrator;
    END IF;
END $$;

ALTER ROLE ledger_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'migrator';
ALTER ROLE ledger_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD :'runtime';
ALTER ROLE ledger_migrator IN DATABASE :"db" SET search_path = ledger;
ALTER ROLE ledger_runtime IN DATABASE :"db" SET search_path = ledger;

REVOKE ALL ON DATABASE :"db" FROM PUBLIC, ledger_runtime, ledger_migrator;
GRANT CONNECT ON DATABASE :"db" TO ledger_runtime, ledger_migrator;
REVOKE ALL ON SCHEMA public FROM PUBLIC, ledger_runtime, ledger_migrator;
REVOKE ALL ON SCHEMA ledger FROM PUBLIC, ledger_runtime;
GRANT USAGE ON SCHEMA ledger TO ledger_runtime;

-- Provisioning manages infrastructure roles, schema, PUBLIC/default restrictions,
-- and Flyway history protection. Financial migrations explicitly manage ledger_runtime
-- grants on financial tables, columns, sequences and routines; repeated provisioning
-- must preserve those approved runtime grants.
REVOKE ALL ON ALL TABLES IN SCHEMA ledger FROM PUBLIC;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA ledger FROM PUBLIC;
REVOKE ALL ON ALL ROUTINES IN SCHEMA ledger FROM PUBLIC;

DO $$
BEGIN
    IF to_regclass('ledger.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON TABLE ledger.flyway_schema_history FROM PUBLIC, ledger_runtime;
    END IF;
END $$;

-- Global defaults include PUBLIC EXECUTE on functions. Schema-only revocation cannot remove it.
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator REVOKE ALL ON FUNCTIONS FROM PUBLIC, ledger_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator REVOKE ALL ON TABLES FROM PUBLIC, ledger_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator REVOKE ALL ON SEQUENCES FROM PUBLIC, ledger_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator IN SCHEMA ledger REVOKE ALL ON FUNCTIONS FROM PUBLIC, ledger_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator IN SCHEMA ledger REVOKE ALL ON TABLES FROM PUBLIC, ledger_runtime;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator IN SCHEMA ledger REVOKE ALL ON SEQUENCES FROM PUBLIC, ledger_runtime;
COMMIT;
