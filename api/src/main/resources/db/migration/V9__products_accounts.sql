-- Products (current, savings, fixed deposit), their charges, customer accounts, every movement on them, and holds.
-- Every account belongs to a product, and every product names the GL account that holds its balances: the GL is the
-- total of its accounts, always (Reports -> Reconciliation proves it).

-- The system itself, as the maker of close-of-business postings. Cannot sign in (inactive, no password).
INSERT INTO staff (id, username, full_name, password_hash, must_change_password, active, created_by)
VALUES ('00000000-0000-0000-0000-000000000001', 'system', 'Close of business (system)', '!', false, false, 'migration')
ON CONFLICT (username) DO NOTHING;

-- Bank-wide limits above which a second person authorises.
CREATE TABLE bank_limits (
    id                        boolean       PRIMARY KEY DEFAULT true CHECK (id),
    transfer_authorise_above  numeric(20,2) NOT NULL CHECK (transfer_authorise_above >= 0),
    cash_authorise_above      numeric(20,2) NOT NULL CHECK (cash_authorise_above >= 0)
);
INSERT INTO bank_limits (transfer_authorise_above, cash_authorise_above) VALUES (5000000, 2000000);

-- What a movement is: every account entry carries one.
CREATE TABLE transaction_codes (
    code  varchar(6)   PRIMARY KEY,
    name  varchar(80)  NOT NULL
);
INSERT INTO transaction_codes (code, name) VALUES
    ('TRF', 'Transfer'), ('DEP', 'Cash deposit'), ('WDL', 'Cash withdrawal'), ('INT', 'Interest'),
    ('CHG', 'Charge'), ('FDO', 'Fixed deposit placed'), ('FDM', 'Fixed deposit matured'), ('REV', 'Reversal'),
    ('TIL', 'Till and vault');

CREATE TABLE charges (
    id            uuid PRIMARY KEY,
    code          varchar(20)   NOT NULL UNIQUE,
    name          varchar(120)  NOT NULL,
    kind          varchar(12)   NOT NULL CHECK (kind IN ('MONTHLY', 'TRANSACTION')),
    event         varchar(20)   CHECK (event IN ('TRANSFER_OUT', 'WITHDRAWAL')),
    flat_amount   numeric(20,2) NOT NULL DEFAULT 0 CHECK (flat_amount >= 0),
    percent       numeric(7,4)  NOT NULL DEFAULT 0 CHECK (percent >= 0 AND percent <= 100),
    min_amount    numeric(20,2) CHECK (min_amount >= 0),
    max_amount    numeric(20,2) CHECK (max_amount >= 0),
    income_gl_id  uuid          NOT NULL REFERENCES gl_accounts (id),
    active        boolean       NOT NULL DEFAULT true,
    created_at    timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT charges_event CHECK ((kind = 'TRANSACTION') = (event IS NOT NULL))
);

CREATE TABLE products (
    id                   uuid PRIMARY KEY,
    code                 varchar(20)   NOT NULL UNIQUE,
    name                 varchar(120)  NOT NULL,
    line                 varchar(15)   NOT NULL CHECK (line IN ('CURRENT', 'SAVINGS', 'FIXED_DEPOSIT')),
    currency             char(3)       NOT NULL,
    balance_gl_id        uuid          NOT NULL REFERENCES gl_accounts (id),   -- customers' balances (a liability)
    interest_gl_id       uuid          REFERENCES gl_accounts (id),            -- interest the bank pays (an expense)
    interest_rate        numeric(7,4)  NOT NULL DEFAULT 0 CHECK (interest_rate >= 0 AND interest_rate <= 100),
    capitalise           varchar(12)   NOT NULL DEFAULT 'MONTHLY' CHECK (capitalise IN ('MONTHLY', 'AT_MATURITY', 'NONE')),
    min_balance          numeric(20,2) NOT NULL DEFAULT 0 CHECK (min_balance >= 0),
    min_opening          numeric(20,2) NOT NULL DEFAULT 0 CHECK (min_opening >= 0),
    dormant_after_days   integer       CHECK (dormant_after_days > 0),
    term_days            integer       CHECK (term_days > 0),                 -- fixed deposits
    status               varchar(10)   NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRED')),
    created_at           timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT products_interest_gl CHECK (interest_rate = 0 OR interest_gl_id IS NOT NULL),
    CONSTRAINT products_deposit_term CHECK ((line = 'FIXED_DEPOSIT') = (term_days IS NOT NULL))
);

CREATE TABLE product_charges (
    product_id  uuid NOT NULL REFERENCES products (id),
    charge_id   uuid NOT NULL REFERENCES charges (id),
    PRIMARY KEY (product_id, charge_id)
);

CREATE SEQUENCE account_number_seq START 1000001;

CREATE TABLE accounts (
    id                   uuid PRIMARY KEY,
    number               varchar(14)   NOT NULL UNIQUE,
    customer_id          uuid          NOT NULL REFERENCES customers (id),
    product_id           uuid          NOT NULL REFERENCES products (id),
    branch_id            uuid          NOT NULL REFERENCES branches (id),
    currency             char(3)       NOT NULL,
    title                varchar(200)  NOT NULL,
    status               varchar(10)   NOT NULL CHECK (status IN ('PENDING', 'ACTIVE', 'DORMANT', 'CLOSED', 'REJECTED')),
    balance              numeric(20,2) NOT NULL DEFAULT 0,
    accrued_interest     numeric(20,6) NOT NULL DEFAULT 0,
    interest_rate        numeric(7,4),                     -- fixed deposits: the rate agreed when placed
    restriction          varchar(12)   NOT NULL DEFAULT 'NONE' CHECK (restriction IN ('NONE', 'NO_DEBITS', 'NO_CREDITS', 'ALL')),
    restriction_reason   varchar(200),
    opened_on            date,
    closed_on            date,
    last_activity_on     date,
    principal            numeric(20,2),                    -- fixed deposits
    maturity_date        date,
    maturity_instruction varchar(10)   CHECK (maturity_instruction IN ('PAY_OUT', 'ROLL_OVER')),
    payout_account_id    uuid          REFERENCES accounts (id),
    funding_account_id   uuid          REFERENCES accounts (id),
    created_at           timestamptz   NOT NULL DEFAULT now(),
    created_by           uuid          NOT NULL REFERENCES staff (id),
    approved_by          uuid          REFERENCES staff (id),
    CONSTRAINT accounts_four_eyes CHECK (approved_by IS NULL OR approved_by <> created_by),
    CONSTRAINT accounts_not_negative CHECK (balance >= 0)
);
CREATE INDEX accounts_customer ON accounts (customer_id);
CREATE INDEX accounts_product ON accounts (product_id, status);

-- Every movement on an account, with the balance after it and the journal entry it belongs to. Never changed.
CREATE TABLE account_entries (
    id             bigserial PRIMARY KEY,
    account_id     uuid          NOT NULL REFERENCES accounts (id),
    journal_id     bigint        NOT NULL REFERENCES journal_entries (id),
    business_date  date          NOT NULL,
    value_date     date          NOT NULL,
    code           varchar(6)    NOT NULL REFERENCES transaction_codes (code),
    narrative      varchar(300)  NOT NULL,
    debit          numeric(20,2) NOT NULL DEFAULT 0,
    credit         numeric(20,2) NOT NULL DEFAULT 0,
    balance_after  numeric(20,2) NOT NULL,
    created_at     timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT account_entries_one_side CHECK ((debit > 0 AND credit = 0) OR (credit > 0 AND debit = 0))
);
CREATE INDEX account_entries_account ON account_entries (account_id, id);
CREATE INDEX account_entries_journal ON account_entries (journal_id);
CREATE TRIGGER account_entries_append_only BEFORE UPDATE OR DELETE ON account_entries FOR EACH ROW EXECUTE FUNCTION forbid_change();

-- Money set aside on an account (a court order, a pending payment...): not available until released.
CREATE TABLE holds (
    id           uuid PRIMARY KEY,
    account_id   uuid          NOT NULL REFERENCES accounts (id),
    amount       numeric(20,2) NOT NULL CHECK (amount > 0),
    reason       varchar(200)  NOT NULL,
    until_date   date,
    status       varchar(10)   NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RELEASED')),
    created_at   timestamptz   NOT NULL DEFAULT now(),
    created_by   uuid          NOT NULL REFERENCES staff (id),
    released_at  timestamptz,
    released_by  uuid          REFERENCES staff (id)
);
CREATE INDEX holds_account ON holds (account_id, status);

GRANT SELECT ON transaction_codes TO "${app_role}";
GRANT SELECT, UPDATE ON bank_limits TO "${app_role}";
GRANT SELECT, INSERT, UPDATE ON charges, products, accounts, holds TO "${app_role}";
GRANT SELECT, INSERT, DELETE ON product_charges TO "${app_role}";
GRANT SELECT, INSERT ON account_entries TO "${app_role}";
GRANT USAGE ON SEQUENCE account_number_seq, account_entries_id_seq TO "${app_role}";
