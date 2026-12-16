CREATE TABLE ledger.users (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    email varchar(255) NOT NULL UNIQUE,
    full_name varchar(150) NOT NULL CHECK (length(trim(full_name)) > 0),
    password_hash varchar(255) NOT NULL,
    role varchar(20) NOT NULL DEFAULT 'CUSTOMER' CHECK (role IN ('CUSTOMER','ADMIN','AUDITOR')),
    status varchar(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUSPENDED','CLOSED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_users_email_lower ON ledger.users (lower(email));

CREATE TABLE ledger.currencies (
    code char(3) PRIMARY KEY CHECK (code IN ('TRY','USD','EUR')),
    name varchar(64) NOT NULL,
    minor_unit_scale smallint NOT NULL DEFAULT 2 CHECK (minor_unit_scale = 2),
    is_active boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO ledger.currencies(code,name) VALUES ('TRY','Turkish Lira'),('USD','US Dollar'),('EUR','Euro');
