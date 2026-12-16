CREATE FUNCTION ledger.prevent_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Immutable financial record' USING ERRCODE = '23001';
END $$;

CREATE TRIGGER trg_ledger_entries_immutable BEFORE UPDATE OR DELETE ON ledger.ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER audit_immutable BEFORE UPDATE OR DELETE ON ledger.audit_logs
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER transactions_no_delete BEFORE DELETE ON ledger.financial_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER keys_no_delete BEFORE DELETE OR UPDATE ON ledger.idempotency_keys
    FOR EACH ROW WHEN (OLD.status <> 'IN_PROGRESS') EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER no_truncate BEFORE TRUNCATE ON ledger.ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER no_truncate BEFORE TRUNCATE ON ledger.audit_logs
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER no_truncate BEFORE TRUNCATE ON ledger.financial_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_mutation();
CREATE TRIGGER no_truncate BEFORE TRUNCATE ON ledger.idempotency_keys
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.prevent_mutation();

CREATE FUNCTION ledger.guard_account() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_user = 'ledger_runtime' AND (NEW.user_id IS NULL OR
       (TG_OP = 'INSERT' AND NEW.version <> 0) OR (TG_OP = 'UPDATE' AND NEW.version <> OLD.version + 1)) THEN
        RAISE EXCEPTION 'Invalid account metadata' USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.balance <> 0 OR NEW.status <> 'ACTIVE' OR NOT EXISTS
            (SELECT FROM ledger.currencies WHERE code = NEW.currency_code AND is_active) THEN
            RAISE EXCEPTION 'Invalid opening state' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'CLOSED' OR
        (NEW.id, NEW.account_number, NEW.user_id, NEW.currency_code, NEW.account_category,
         NEW.account_type, NEW.normal_balance, NEW.allow_negative_balance, NEW.created_at)
        IS DISTINCT FROM
        (OLD.id, OLD.account_number, OLD.user_id, OLD.currency_code, OLD.account_category,
         OLD.account_type, OLD.normal_balance, OLD.allow_negative_balance, OLD.created_at) THEN
        RAISE EXCEPTION 'Immutable account state' USING ERRCODE = '23001';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER account_guard BEFORE INSERT OR UPDATE ON ledger.accounts
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_account();

CREATE FUNCTION ledger.guard_transaction() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW) - ARRAY['status','posted_at','failure_reason','reversed_at'])
       IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['status','posted_at','failure_reason','reversed_at'])
       OR NOT ((OLD.status = 'PENDING' AND NEW.status IN ('POSTED','FAILED'))
          OR (OLD.status = 'POSTED' AND NEW.status = 'REVERSED' AND OLD.posted_at = NEW.posted_at
              AND OLD.transaction_type <> 'REVERSAL')) THEN
        RAISE EXCEPTION 'Invalid transaction transition' USING ERRCODE = '23001';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER transaction_guard BEFORE UPDATE ON ledger.financial_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_transaction();

CREATE FUNCTION ledger.guard_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM ledger.financial_transactions t JOIN ledger.accounts a ON a.id = NEW.account_id
        WHERE t.id = NEW.transaction_id AND t.status = 'PENDING' AND t.currency_code = NEW.currency_code
          AND a.currency_code = NEW.currency_code FOR UPDATE OF t) THEN
        RAISE EXCEPTION 'Finalized transaction or currency mismatch' USING ERRCODE = '23001';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_ledger_entries_insert_guard BEFORE INSERT ON ledger.ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_entry();

-- Deferred events see the final header, even when queued by the original PENDING insert.
CREATE FUNCTION ledger.verify_transaction_integrity() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, ledger, pg_temp AS $$
DECLARE
    tx ledger.financial_transactions;
    tx_id uuid;
    src ledger.accounts;
    dst ledger.accounts;
    legs integer;
BEGIN
    IF TG_TABLE_NAME = 'ledger_entries' THEN tx_id := NEW.transaction_id;
    ELSE tx_id := NEW.id;
    END IF;
    SELECT * INTO STRICT tx FROM ledger.financial_transactions WHERE id = tx_id;
    SELECT count(*) INTO legs FROM ledger.ledger_entries WHERE transaction_id = tx_id;
    IF tx.status = 'PENDING' OR (tx.status = 'FAILED' AND legs <> 0) THEN
        RAISE EXCEPTION 'Incomplete transaction or failed transaction with entries';
    END IF;
    IF tx.status = 'FAILED' THEN RETURN NULL; END IF;

    -- Sequence uniqueness plus two exact legs also proves equal debit/credit totals.
    IF legs <> 2 OR EXISTS (
        SELECT FROM ledger.ledger_entries e WHERE e.transaction_id = tx_id AND
          (e.amount <> tx.amount OR e.currency_code <> tx.currency_code OR NOT (
            (e.entry_sequence = 1 AND e.direction = 'DEBIT' AND e.account_id = tx.source_account_id)
            OR (e.entry_sequence = 2 AND e.direction = 'CREDIT' AND e.account_id = tx.destination_account_id)))) THEN
        RAISE EXCEPTION 'Invalid journal legs';
    END IF;
    SELECT * INTO STRICT src FROM ledger.accounts WHERE id = tx.source_account_id;
    SELECT * INTO STRICT dst FROM ledger.accounts WHERE id = tx.destination_account_id;
    IF NOT (CASE tx.transaction_type
        WHEN 'TRANSFER' THEN src.user_id IS NOT NULL AND dst.user_id IS NOT NULL
        WHEN 'SIMULATED_WITHDRAWAL' THEN src.user_id IS NOT NULL AND dst.account_type = 'SYSTEM_RESERVE'
        WHEN 'REVERSAL' THEN tx.status = 'POSTED' AND EXISTS (
            SELECT FROM ledger.financial_transactions original
            WHERE original.id = tx.reversal_of_transaction_id AND original.status = 'REVERSED'
              AND original.transaction_type <> 'REVERSAL' AND original.amount = tx.amount
              AND original.currency_code = tx.currency_code AND original.source_account_id = dst.id
              AND original.destination_account_id = src.id)
        ELSE src.account_type = 'SYSTEM_RESERVE' AND dst.user_id IS NOT NULL END) THEN
        RAISE EXCEPTION 'Invalid account types or reversal';
    END IF;
    -- Rechecking the original two exact legs on POSTED -> REVERSED proves the mirror in both directions.
    IF tx.status = 'REVERSED' AND NOT EXISTS (SELECT FROM ledger.financial_transactions
            WHERE reversal_of_transaction_id = tx.id AND status = 'POSTED') THEN
        RAISE EXCEPTION 'Missing compensating transaction';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER trg_ft_integrity AFTER INSERT OR UPDATE ON ledger.financial_transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger.verify_transaction_integrity();
CREATE CONSTRAINT TRIGGER trg_ledger_entries_integrity AFTER INSERT ON ledger.ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger.verify_transaction_integrity();

CREATE FUNCTION ledger.verify_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM ledger.idempotency_keys k JOIN ledger.financial_transactions t ON t.id = k.transaction_id
        WHERE k.id = NEW.id AND t.initiated_by_user_id = k.scope_user_id AND t.transaction_type = k.operation_type
          AND ((k.status = 'FAILED' AND t.status = 'FAILED') OR
               (k.status = 'COMPLETED' AND t.status IN ('POSTED','REVERSED')))) THEN
        RAISE EXCEPTION 'Unfinished or inconsistent idempotency key';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER finalized_key AFTER INSERT OR UPDATE ON ledger.idempotency_keys
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger.verify_key();

-- Table-level user and key INSERT grants must never mint an administrator or a cached outcome.
CREATE FUNCTION ledger.guard_runtime_input() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_user = 'ledger_runtime' THEN
        IF TG_TABLE_NAME = 'users' THEN
            IF TG_OP = 'INSERT' THEN
                IF NEW.role <> 'CUSTOMER' OR NEW.status <> 'ACTIVE' THEN
                    RAISE EXCEPTION 'Invalid registration' USING ERRCODE = '42501';
                END IF;
            ELSIF (NEW.id,NEW.role,NEW.status,NEW.email,NEW.password_hash,NEW.created_at)
                IS DISTINCT FROM (OLD.id,OLD.role,OLD.status,OLD.email,OLD.password_hash,OLD.created_at) THEN
                RAISE EXCEPTION 'Protected identity' USING ERRCODE = '42501';
            END IF;
        ELSIF TG_TABLE_NAME = 'idempotency_keys' THEN
            IF NEW.status <> 'IN_PROGRESS' THEN
                RAISE EXCEPTION 'Cannot forge cached outcome' USING ERRCODE = '42501';
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER protect_identity BEFORE INSERT OR UPDATE ON ledger.users
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_runtime_input();
CREATE TRIGGER protect_response BEFORE INSERT ON ledger.idempotency_keys
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_runtime_input();

-- Private implementation, reachable only through the two restricted entry points below.
CREATE FUNCTION ledger.apply_posting(
    actor uuid, request_key text, fingerprint text, reference text, operation text,
    debit_id uuid, credit_id uuid, currency text, quantity numeric, original_id uuid,
    memo text, correlation text, address inet
) RETURNS jsonb LANGUAGE plpgsql SET search_path = pg_catalog, ledger, pg_temp AS $$
DECLARE
    actor_kind text;
    canonical text;
    claim uuid;
    cached ledger.idempotency_keys;
    original ledger.financial_transactions;
    src ledger.accounts;
    dst ledger.accounts;
    tx_id uuid;
    debit_after numeric;
    credit_after numeric;
    failure text;
    result jsonb;
BEGIN
    memo := pg_catalog.btrim(coalesce(memo,''));
    IF actor IS NULL OR request_key IS NULL OR request_key !~ '^[^[:space:]]{1,128}$'
       OR fingerprint IS NULL OR fingerprint !~ '^[a-f0-9]{64}$'
       OR reference IS NULL OR reference !~ '^[a-zA-Z0-9_-]{1,64}$'
       OR pg_catalog.length(memo) > 500 OR (correlation IS NOT NULL AND correlation !~ '^[a-zA-Z0-9_-]{1,64}$')
       OR operation IS NULL OR operation NOT IN
           ('OPENING_FUNDING','SIMULATED_DEPOSIT','SIMULATED_WITHDRAWAL','TRANSFER','REVERSAL') THEN
        RAISE EXCEPTION 'Invalid command' USING ERRCODE = '22023';
    END IF;

    -- The trusted application supplies identity. Lock current authorization through replay/commit.
    SELECT role INTO actor_kind FROM ledger.users WHERE id = actor AND status = 'ACTIVE' FOR SHARE;
    IF NOT FOUND OR (operation = 'TRANSFER' AND (actor_kind <> 'CUSTOMER' OR NOT EXISTS
          (SELECT FROM ledger.accounts WHERE id = debit_id AND user_id = actor)))
       OR (operation <> 'TRANSFER' AND actor_kind <> 'ADMIN') THEN
        RAISE EXCEPTION 'Forbidden' USING ERRCODE = '42501';
    END IF;
    IF operation = 'REVERSAL' THEN
        IF original_id IS NULL THEN RAISE EXCEPTION 'Original required' USING ERRCODE = '22023'; END IF;
        canonical := 'REVERSAL|' || original_id || '|' || memo;
    ELSE
        IF original_id IS NOT NULL OR debit_id IS NULL OR credit_id IS NULL OR debit_id = credit_id
           OR currency IS NULL OR currency NOT IN ('TRY','USD','EUR')
           OR quantity IS NULL OR quantity IN ('NaN','Infinity','-Infinity') OR quantity <= 0
           OR quantity <> pg_catalog.trunc(quantity,2) THEN
            RAISE EXCEPTION 'Invalid posting parameters' USING ERRCODE = '22023';
        END IF;
        IF quantity > 999999999999999.99 THEN
            RAISE EXCEPTION 'Amount exceeds limit' USING ERRCODE = '23514';
        END IF;
        canonical := operation || '|' || debit_id || '|' || credit_id || '|' || currency
            || '|' || quantity::numeric(19,2)::text || '|' || memo;
    END IF;
    IF fingerprint <> pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(canonical,'UTF8')),'hex') THEN
        RAISE EXCEPTION 'Invalid fingerprint' USING ERRCODE = '22023';
    END IF;

    INSERT INTO ledger.idempotency_keys(scope_user_id,operation_type,idempotency_key,request_hash)
    VALUES (actor,operation,request_key,fingerprint)
    ON CONFLICT ON CONSTRAINT uq_idempotency_scope DO NOTHING RETURNING id INTO claim;
    IF NOT FOUND THEN
        SELECT * INTO STRICT cached FROM ledger.idempotency_keys
            WHERE scope_user_id = actor AND operation_type = operation AND idempotency_key = request_key;
        IF cached.request_hash <> fingerprint THEN
            RAISE EXCEPTION 'Idempotency conflict' USING ERRCODE = 'FL409';
        END IF;
        RETURN cached.response_body;
    END IF;

    IF operation = 'REVERSAL' THEN
        SELECT * INTO original FROM ledger.financial_transactions WHERE id = original_id FOR UPDATE;
        IF NOT FOUND OR original.transaction_type = 'REVERSAL' OR original.status = 'FAILED' THEN
            RAISE EXCEPTION 'Invalid reversal target' USING ERRCODE = '22023';
        END IF;
        IF original.status <> 'POSTED' THEN
            RAISE EXCEPTION 'Already reversed' USING ERRCODE = 'FL410';
        END IF;
        debit_id := original.destination_account_id;
        credit_id := original.source_account_id;
        quantity := original.amount;
        currency := original.currency_code;
    END IF;

    PERFORM id FROM ledger.accounts WHERE id IN (debit_id,credit_id) ORDER BY id ASC FOR UPDATE;
    SELECT * INTO src FROM ledger.accounts WHERE id = debit_id;
    SELECT * INTO dst FROM ledger.accounts WHERE id = credit_id;
    IF src.id IS NULL OR dst.id IS NULL OR src.currency_code <> currency OR dst.currency_code <> currency
       OR (operation = 'TRANSFER' AND (src.user_id IS DISTINCT FROM actor OR dst.user_id IS NULL))
       OR (operation IN ('OPENING_FUNDING','SIMULATED_DEPOSIT') AND
           (src.account_type <> 'SYSTEM_RESERVE' OR dst.user_id IS NULL))
       OR (operation = 'SIMULATED_WITHDRAWAL' AND
           (src.user_id IS NULL OR dst.account_type <> 'SYSTEM_RESERVE')) THEN
        RAISE EXCEPTION 'Invalid account pair' USING ERRCODE = '22023';
    END IF;

    debit_after := src.balance + CASE WHEN src.normal_balance = 'DEBIT' THEN quantity ELSE -quantity END;
    credit_after := dst.balance + CASE WHEN dst.normal_balance = 'CREDIT' THEN quantity ELSE -quantity END;
    IF NOT EXISTS (SELECT FROM ledger.currencies WHERE code = currency AND is_active FOR SHARE) THEN
        failure := 'CURRENCY_INACTIVE';
    ELSIF 'CLOSED' IN (src.status,dst.status) THEN failure := 'ACCOUNT_CLOSED';
    ELSIF 'FROZEN' IN (src.status,dst.status) THEN failure := 'ACCOUNT_FROZEN';
    ELSIF operation = 'OPENING_FUNDING' AND EXISTS
        (SELECT FROM ledger.ledger_entries WHERE account_id = credit_id) THEN failure := 'ALREADY_FUNDED';
    ELSIF (debit_after < 0 AND NOT src.allow_negative_balance)
       OR (credit_after < 0 AND NOT dst.allow_negative_balance) THEN failure := 'INSUFFICIENT_FUNDS';
    ELSIF pg_catalog.abs(debit_after) > 999999999999999.99 OR pg_catalog.abs(credit_after) > 999999999999999.99 THEN
        RAISE EXCEPTION 'Balance overflow' USING ERRCODE = '23514';
    END IF;

    INSERT INTO ledger.financial_transactions(reference_code,transaction_type,currency_code,amount,
        source_account_id,destination_account_id,description,initiated_by_user_id,reversal_of_transaction_id)
    VALUES (reference,operation,currency,quantity,debit_id,credit_id,memo,actor,original_id) RETURNING id INTO tx_id;

    IF failure IS NULL THEN
        UPDATE ledger.accounts SET balance = debit_after, version = version+1, updated_at = pg_catalog.clock_timestamp()
            WHERE id = debit_id;
        INSERT INTO ledger.ledger_entries(transaction_id,account_id,direction,amount,currency_code,balance_after,entry_sequence)
            VALUES (tx_id,debit_id,'DEBIT',quantity,currency,debit_after,1);
        UPDATE ledger.accounts SET balance = credit_after, version = version+1, updated_at = pg_catalog.clock_timestamp()
            WHERE id = credit_id;
        INSERT INTO ledger.ledger_entries(transaction_id,account_id,direction,amount,currency_code,balance_after,entry_sequence)
            VALUES (tx_id,credit_id,'CREDIT',quantity,currency,credit_after,2);
        UPDATE ledger.financial_transactions SET status = 'POSTED', posted_at = pg_catalog.clock_timestamp() WHERE id = tx_id;
        IF operation = 'REVERSAL' THEN
            UPDATE ledger.financial_transactions SET status = 'REVERSED', reversed_at = pg_catalog.clock_timestamp()
                WHERE id = original_id;
        END IF;
    ELSE
        UPDATE ledger.financial_transactions SET status = 'FAILED', failure_reason = failure WHERE id = tx_id;
    END IF;

    result := pg_catalog.jsonb_build_object('transactionId',tx_id,'referenceCode',reference,
        'status',CASE WHEN failure IS NULL THEN 201 ELSE 422 END,'error',failure);
    UPDATE ledger.idempotency_keys SET status = CASE WHEN failure IS NULL THEN 'COMPLETED' ELSE 'FAILED' END,
        transaction_id = tx_id, response_status_code = (result->>'status')::smallint, response_body = result,
        updated_at = pg_catalog.clock_timestamp() WHERE id = claim;
    INSERT INTO ledger.audit_logs(event_type,actor_user_id,actor_role,entity_type,entity_id,action,outcome,
        correlation_id,ip_address,metadata)
    VALUES (operation || CASE WHEN failure IS NULL THEN '_POSTED' ELSE '_FAILED' END, actor,actor_kind,
        'FINANCIAL_TRANSACTION',tx_id,CASE WHEN operation = 'REVERSAL' THEN 'REVERSE' ELSE 'POST' END,
        CASE WHEN failure IS NULL THEN 'SUCCESS' ELSE 'FAILURE' END,correlation,address,
        pg_catalog.jsonb_build_object('reason',failure));
    RETURN result;
END $$;

CREATE FUNCTION ledger.post_financial_transaction(
    p_scope_user_id uuid, p_idempotency_key text, p_request_hash text, p_reference_code text,
    p_transaction_type text, p_source_account_id uuid, p_destination_account_id uuid,
    p_currency_code text, p_amount numeric, p_description text, p_correlation_id text, p_ip_address inet
) RETURNS jsonb LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, ledger, pg_temp
AS $$ SELECT ledger.apply_posting($1,$2,$3,$4,$5,$6,$7,$8,$9,NULL,$10,$11,$12) $$;

CREATE FUNCTION ledger.post_reversal_transaction(
    p_admin_user_id uuid, p_idempotency_key text, p_request_hash text, p_reference_code text,
    p_original_tx_id uuid, p_description text, p_correlation_id text, p_ip_address inet
) RETURNS jsonb LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, ledger, pg_temp
AS $$ SELECT ledger.apply_posting($1,$2,$3,$4,'REVERSAL',NULL,NULL,NULL,NULL,$5,$6,$7,$8) $$;

REVOKE ALL ON FUNCTION ledger.apply_posting, ledger.post_financial_transaction,
    ledger.post_reversal_transaction FROM PUBLIC, ledger_runtime;
