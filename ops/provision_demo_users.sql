-- Reproducible privileged demo-user provisioning (executed as ledger_migrator or finledger).
-- Requires pre-hashed BCrypt ($2a$/$2b$) password hashes via environment variables;
-- NEVER commit plaintext passwords or hashes to source control.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\getenv admin_hash DEMO_ADMIN_PASSWORD_HASH
\getenv customer_hash DEMO_CUSTOMER_PASSWORD_HASH
\getenv auditor_hash DEMO_AUDITOR_PASSWORD_HASH

SELECT length(:'admin_hash') >= 50
   AND length(:'customer_hash') >= 50
   AND length(:'auditor_hash') >= 50
   AND :'admin_hash' LIKE '$2%'
   AND :'customer_hash' LIKE '$2%'
   AND :'auditor_hash' LIKE '$2%' AS valid_hashes
\gset
\if :valid_hashes
\else
    DO $$ BEGIN RAISE EXCEPTION 'Provide valid BCrypt hashes via DEMO_ADMIN_PASSWORD_HASH, DEMO_CUSTOMER_PASSWORD_HASH and DEMO_AUDITOR_PASSWORD_HASH'; END $$;
\endif

BEGIN;
INSERT INTO ledger.users (email, full_name, password_hash, role, status)
VALUES
    ('admin@finledger.local', 'Demo Administrator', :'admin_hash', 'ADMIN', 'ACTIVE'),
    ('customer@finledger.local', 'Demo Customer', :'customer_hash', 'CUSTOMER', 'ACTIVE'),
    ('auditor@finledger.local', 'Demo Auditor', :'auditor_hash', 'AUDITOR', 'ACTIVE')
ON CONFLICT (email) DO UPDATE
    SET password_hash = EXCLUDED.password_hash,
        updated_at = now();
COMMIT;
