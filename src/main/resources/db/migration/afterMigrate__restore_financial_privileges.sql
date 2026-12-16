-- Fail closed if any managed object is outside the migration owner's authority.
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_catalog.pg_class
            WHERE relnamespace='ledger'::pg_catalog.regnamespace
              AND relkind IN ('r','p','v','m','f','S') AND relowner <> current_user::pg_catalog.regrole)
        OR EXISTS (SELECT FROM pg_catalog.pg_proc
            WHERE pronamespace='ledger'::pg_catalog.regnamespace AND proowner <> current_user::pg_catalog.regrole)
        OR EXISTS (SELECT FROM pg_catalog.pg_namespace
            WHERE nspname='ledger' AND nspowner <> current_user::pg_catalog.regrole) THEN
        RAISE EXCEPTION 'Ledger privilege policy requires migration ownership';
    END IF;
END $$;

REVOKE ALL ON SCHEMA ledger FROM PUBLIC, ledger_runtime CASCADE;
REVOKE ALL ON ALL TABLES IN SCHEMA ledger FROM PUBLIC, ledger_runtime CASCADE;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA ledger FROM PUBLIC, ledger_runtime CASCADE;
REVOKE ALL ON ALL ROUTINES IN SCHEMA ledger FROM PUBLIC, ledger_runtime CASCADE;

-- Explicitly clear column ACLs independently of their table ACL.
DO $$
DECLARE
    target record;
BEGIN
    FOR target IN
        SELECT c.relname, pg_catalog.string_agg(pg_catalog.quote_ident(a.attname), ', ' ORDER BY a.attnum) AS columns
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid
        WHERE c.relnamespace='ledger'::pg_catalog.regnamespace AND c.relkind IN ('r','p','v','m','f')
          AND a.attnum>0 AND NOT a.attisdropped AND a.attacl IS NOT NULL
        GROUP BY c.relname
    LOOP
        EXECUTE pg_catalog.format('REVOKE ALL (%s) ON TABLE ledger.%I FROM PUBLIC, ledger_runtime CASCADE',
            target.columns,target.relname);
    END LOOP;
END $$;

GRANT USAGE ON SCHEMA ledger TO ledger_runtime;
GRANT SELECT ON ledger.users, ledger.accounts, ledger.currencies, ledger.ledger_entries,
    ledger.financial_transactions, ledger.audit_logs, ledger.idempotency_keys, ledger.reconciliation_runs
    TO ledger_runtime;
GRANT INSERT, UPDATE ON ledger.users, ledger.reconciliation_runs TO ledger_runtime;
GRANT INSERT ON ledger.accounts, ledger.audit_logs, ledger.idempotency_keys TO ledger_runtime;
GRANT UPDATE (status,updated_at,version) ON ledger.accounts TO ledger_runtime;
GRANT EXECUTE ON FUNCTION
    ledger.post_financial_transaction(uuid,text,text,text,text,uuid,uuid,text,numeric,text,text,inet),
    ledger.post_reversal_transaction(uuid,text,text,text,uuid,text,text,inet)
    TO ledger_runtime;

-- A grant from an unrelated grantor can survive a REVOKE with a warning.
DO $$
BEGIN
    IF EXISTS (
        SELECT FROM (
            SELECT nspacl AS acl FROM pg_catalog.pg_namespace WHERE nspname='ledger'
            UNION ALL SELECT relacl FROM pg_catalog.pg_class WHERE relnamespace='ledger'::pg_catalog.regnamespace
            UNION ALL SELECT attacl FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid=a.attrelid
                WHERE c.relnamespace='ledger'::pg_catalog.regnamespace
            UNION ALL SELECT proacl FROM pg_catalog.pg_proc WHERE pronamespace='ledger'::pg_catalog.regnamespace
        ) objects CROSS JOIN LATERAL pg_catalog.aclexplode(objects.acl) permissions
        WHERE grantee=0 OR (grantee='ledger_runtime'::pg_catalog.regrole
            AND (grantor<>current_user::pg_catalog.regrole OR is_grantable))
    ) THEN
        RAISE EXCEPTION 'Unexpected ledger privilege remains after remediation';
    END IF;
END $$;
