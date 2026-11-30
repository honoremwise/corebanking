-- Foreign currencies: daily rates (finance enters, a second finance officer approves), foreign-currency accounts,
-- nostro accounts, and position accounting. Each foreign currency has a position account in that currency and an
-- equivalent in RWF: a posting that leaves one currency out of balance is completed through them at the mid rate, and
-- close of business revalues each position at the day's mid rate (gain or loss to 4300).

CREATE TABLE currencies (
    code    char(3)      PRIMARY KEY,
    name    varchar(60)  NOT NULL,
    active  boolean      NOT NULL DEFAULT true
);
INSERT INTO currencies (code, name) VALUES ('RWF', 'Rwandan franc'), ('USD', 'US dollar'), ('EUR', 'Euro'), ('GBP', 'Pound sterling'), ('KES', 'Kenyan shilling'), ('UGX', 'Ugandan shilling'), ('TZS', 'Tanzanian shilling');

-- RWF for one unit of the currency. Never changed: a new rate is a new row.
CREATE TABLE exchange_rates (
    id            bigserial PRIMARY KEY,
    currency      char(3)       NOT NULL REFERENCES currencies (code),
    effective_on  date          NOT NULL,
    buy           numeric(20,6) NOT NULL CHECK (buy > 0),
    mid           numeric(20,6) NOT NULL CHECK (mid > 0),
    sell          numeric(20,6) NOT NULL CHECK (sell > 0),
    created_by    uuid          NOT NULL REFERENCES staff (id),
    approved_by   uuid          NOT NULL REFERENCES staff (id),
    created_at    timestamptz   NOT NULL DEFAULT now(),
    CHECK (buy <= mid AND mid <= sell),
    CHECK (approved_by <> created_by)
);
CREATE INDEX exchange_rates_current ON exchange_rates (currency, effective_on DESC, id DESC);
CREATE TRIGGER exchange_rates_append_only BEFORE UPDATE OR DELETE ON exchange_rates FOR EACH ROW EXECUTE FUNCTION forbid_change();

INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
SELECT gen_random_uuid(), '4200', 'Foreign exchange income', 'INCOME', 'RWF', id, true, false FROM gl_accounts WHERE code = '4'
ON CONFLICT (code) DO NOTHING;
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
SELECT gen_random_uuid(), '4300', 'Foreign exchange revaluation', 'INCOME', 'RWF', id, true, false FROM gl_accounts WHERE code = '4'
ON CONFLICT (code) DO NOTHING;

INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-USD', 'Nostro accounts (USD)', 'ASSET', 'USD', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-USD', 'Currency position (USD)', 'ASSET', 'USD', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-USD', 'Currency position equivalent (USD in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-USD', 'Customer current accounts (USD)', 'LIABILITY', 'USD', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-USD', 'Customer savings accounts (USD)', 'LIABILITY', 'USD', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-EUR', 'Nostro accounts (EUR)', 'ASSET', 'EUR', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-EUR', 'Currency position (EUR)', 'ASSET', 'EUR', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-EUR', 'Currency position equivalent (EUR in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-EUR', 'Customer current accounts (EUR)', 'LIABILITY', 'EUR', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-EUR', 'Customer savings accounts (EUR)', 'LIABILITY', 'EUR', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-GBP', 'Nostro accounts (GBP)', 'ASSET', 'GBP', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-GBP', 'Currency position (GBP)', 'ASSET', 'GBP', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-GBP', 'Currency position equivalent (GBP in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-GBP', 'Customer current accounts (GBP)', 'LIABILITY', 'GBP', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-GBP', 'Customer savings accounts (GBP)', 'LIABILITY', 'GBP', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-KES', 'Nostro accounts (KES)', 'ASSET', 'KES', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-KES', 'Currency position (KES)', 'ASSET', 'KES', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-KES', 'Currency position equivalent (KES in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-KES', 'Customer current accounts (KES)', 'LIABILITY', 'KES', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-KES', 'Customer savings accounts (KES)', 'LIABILITY', 'KES', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-UGX', 'Nostro accounts (UGX)', 'ASSET', 'UGX', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-UGX', 'Currency position (UGX)', 'ASSET', 'UGX', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-UGX', 'Currency position equivalent (UGX in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-UGX', 'Customer current accounts (UGX)', 'LIABILITY', 'UGX', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-UGX', 'Customer savings accounts (UGX)', 'LIABILITY', 'UGX', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1210-TZS', 'Nostro accounts (TZS)', 'ASSET', 'TZS', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1950-TZS', 'Currency position (TZS)', 'ASSET', 'TZS', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '1951-TZS', 'Currency position equivalent (TZS in RWF)', 'ASSET', 'RWF', id, true, true FROM gl_accounts WHERE code = '1';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2010-TZS', 'Customer current accounts (TZS)', 'LIABILITY', 'TZS', id, true, false FROM gl_accounts WHERE code = '2';
INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting) SELECT gen_random_uuid(), '2020-TZS', 'Customer savings accounts (TZS)', 'LIABILITY', 'TZS', id, true, false FROM gl_accounts WHERE code = '2';

INSERT INTO transaction_codes (code, name) VALUES ('FXC', 'Currency exchange');

GRANT SELECT ON currencies TO "${app_role}";
GRANT SELECT, INSERT ON exchange_rates TO "${app_role}";
GRANT USAGE ON SEQUENCE exchange_rates_id_seq TO "${app_role}";
