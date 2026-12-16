CREATE TABLE ledger.accounts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    account_number varchar(34) NOT NULL UNIQUE,
    user_id uuid REFERENCES ledger.users ON DELETE RESTRICT,
    account_category varchar(20) NOT NULL CHECK (account_category IN ('ASSET','LIABILITY','EQUITY','REVENUE','EXPENSE')),
    account_type varchar(32) NOT NULL,
    normal_balance varchar(6) NOT NULL,
    currency_code char(3) NOT NULL REFERENCES ledger.currencies ON DELETE RESTRICT,
    balance numeric(19,2) NOT NULL DEFAULT 0,
    allow_negative_balance boolean NOT NULL DEFAULT false,
    status varchar(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','FROZEN','CLOSED')),
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_accounts_balance_finite CHECK (balance NOT IN ('NaN','Infinity','-Infinity')),
    CONSTRAINT chk_accounts_balance_bounds CHECK (abs(balance) <= 999999999999999.99),
    CHECK (allow_negative_balance OR balance >= 0),
    CHECK (status <> 'CLOSED' OR balance = 0),
    CHECK ((account_category IN ('ASSET','EXPENSE') AND normal_balance = 'DEBIT')
        OR (account_category IN ('LIABILITY','EQUITY','REVENUE') AND normal_balance = 'CREDIT')),
    CHECK ((user_id IS NOT NULL AND account_type IN ('CUSTOMER_CHECKING','CUSTOMER_SAVINGS')
            AND account_category = 'LIABILITY' AND NOT allow_negative_balance)
        OR (user_id IS NULL AND (
            (account_type = 'SYSTEM_RESERVE' AND account_category = 'ASSET')
            OR (account_type = 'SYSTEM_FEE_REVENUE' AND account_category = 'REVENUE' AND NOT allow_negative_balance)
            OR (account_type = 'SYSTEM_SUSPENSE' AND account_category = 'LIABILITY'))))
);
CREATE INDEX idx_accounts_user_id ON ledger.accounts(user_id) WHERE user_id IS NOT NULL;
CREATE UNIQUE INDEX uq_accounts_system_type_currency ON ledger.accounts(account_type,currency_code) WHERE user_id IS NULL;
INSERT INTO ledger.accounts(account_number,account_type,account_category,normal_balance,currency_code,allow_negative_balance)
SELECT prefix || code, kind, category, normal, code, negative FROM ledger.currencies CROSS JOIN (VALUES
    ('SYS-RESERVE-', 'SYSTEM_RESERVE','ASSET','DEBIT',true),
    ('SYS-FEE-REVENUE-', 'SYSTEM_FEE_REVENUE','REVENUE','CREDIT',false),
    ('SYS-SUSPENSE-', 'SYSTEM_SUSPENSE','LIABILITY','CREDIT',true)
) AS system_accounts(prefix,kind,category,normal,negative);
