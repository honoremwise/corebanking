-- Foreign cash in vaults and tills; interest in suspense on non-performing loans; and daily snapshots of loans and
-- overdrafts so returns can be produced as at any past business date.

-- ---- foreign cash -------------------------------------------------------------------------------------------------
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-USD', 'Vault cash (USD)', 'ASSET', 'USD', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-USD', 'Till cash (USD)', 'ASSET', 'USD', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-EUR', 'Vault cash (EUR)', 'ASSET', 'EUR', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-EUR', 'Till cash (EUR)', 'ASSET', 'EUR', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-GBP', 'Vault cash (GBP)', 'ASSET', 'GBP', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-GBP', 'Till cash (GBP)', 'ASSET', 'GBP', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-KES', 'Vault cash (KES)', 'ASSET', 'KES', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-KES', 'Till cash (KES)', 'ASSET', 'KES', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-UGX', 'Vault cash (UGX)', 'ASSET', 'UGX', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-UGX', 'Till cash (UGX)', 'ASSET', 'UGX', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1010-TZS', 'Vault cash (TZS)', 'ASSET', 'TZS', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1020-TZS', 'Till cash (TZS)', 'ASSET', 'TZS', id, true, false FROM gl_accounts WHERE code = '1' ON CONFLICT (code) DO NOTHING;

-- Foreign-currency cash held by a branch vault or a till (RWF stays on vaults.balance and tills.balance).
CREATE TABLE foreign_cash (
    holder     varchar(5)    NOT NULL CHECK (holder IN ('VAULT', 'TILL')),
    holder_id  uuid          NOT NULL,
    currency   char(3)       NOT NULL REFERENCES currencies (code),
    balance    numeric(20,2) NOT NULL DEFAULT 0 CHECK (balance >= 0),
    counted    numeric(20,2),
    PRIMARY KEY (holder, holder_id, currency)
);
ALTER TABLE cash_movements ADD COLUMN currency char(3) NOT NULL DEFAULT 'RWF';
INSERT INTO risk_weights (gl_code, percent) SELECT code, 0 FROM gl_accounts WHERE code LIKE '1010-%' OR code LIKE '1020-%' ON CONFLICT DO NOTHING;

-- ---- interest in suspense -----------------------------------------------------------------------------------------
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
SELECT gen_random_uuid(), '2460', 'Interest in suspense (non-performing loans)', 'LIABILITY', 'RWF', id, true, false FROM gl_accounts WHERE code = '2'
ON CONFLICT (code) DO NOTHING;
ALTER TABLE loan_classes ADD COLUMN non_performing boolean NOT NULL DEFAULT false;
UPDATE loan_classes SET non_performing = true WHERE code IN ('SUBSTANDARD', 'DOUBTFUL', 'LOSS');
-- The part of an instalment's due, unpaid interest held in suspense rather than in income.
ALTER TABLE loan_schedule ADD COLUMN suspended numeric(20,2) NOT NULL DEFAULT 0 CHECK (suspended >= 0);

-- ---- snapshots for returns as at a date ---------------------------------------------------------------------------
CREATE TABLE loan_snapshots (
    business_date  date          NOT NULL,
    loan_id        uuid          NOT NULL REFERENCES loans (id),
    customer_id    uuid          NOT NULL,
    status         varchar(12)   NOT NULL,
    outstanding    numeric(20,2) NOT NULL,
    days_past_due  integer       NOT NULL,
    class          varchar(12)   NOT NULL,
    provision      numeric(20,2) NOT NULL,
    suspended      numeric(20,2) NOT NULL,
    sector         varchar(20)   NOT NULL,
    PRIMARY KEY (business_date, loan_id)
);
CREATE TABLE overdraft_snapshots (
    business_date    date          NOT NULL,
    account_id       uuid          NOT NULL REFERENCES accounts (id),
    customer_id      uuid          NOT NULL,
    overdraft_limit  numeric(20,2) NOT NULL,
    balance          numeric(20,2) NOT NULL,
    PRIMARY KEY (business_date, account_id)
);

GRANT SELECT, INSERT, UPDATE ON foreign_cash TO "${app_role}";
GRANT SELECT, INSERT, DELETE ON loan_snapshots, overdraft_snapshots TO "${app_role}";
