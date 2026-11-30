-- Lending: loan products, loans, their repayment schedules and events, and BNR's loan classes with provision rates.

INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
SELECT gen_random_uuid(), '2450', 'Deferred loan fees', 'LIABILITY', 'RWF', id, true, false FROM gl_accounts WHERE code = '2'
ON CONFLICT (code) DO NOTHING;

INSERT INTO transaction_codes (code, name) VALUES
    ('LND', 'Loan disbursement'), ('LNR', 'Loan repayment'), ('LNF', 'Loan fee');

-- Days past due -> class -> provision on the outstanding principal. Rates as set by the bank (check BNR's regulation).
CREATE TABLE loan_classes (
    code               varchar(12)  PRIMARY KEY,
    name               varchar(40)  NOT NULL,
    min_days_past_due  integer      NOT NULL CHECK (min_days_past_due >= 0),
    provision_percent  numeric(5,2) NOT NULL CHECK (provision_percent BETWEEN 0 AND 100)
);
INSERT INTO loan_classes VALUES
    ('NORMAL', 'Normal', 0, 1), ('WATCH', 'Watch', 31, 3), ('SUBSTANDARD', 'Substandard', 91, 20),
    ('DOUBTFUL', 'Doubtful', 181, 50), ('LOSS', 'Loss', 361, 100);

CREATE TABLE loan_products (
    id                    uuid PRIMARY KEY,
    code                  varchar(20)   NOT NULL UNIQUE,
    name                  varchar(120)  NOT NULL,
    method                varchar(10)   NOT NULL CHECK (method IN ('ANNUITY', 'DECLINING', 'FLAT')),
    interest_rate         numeric(7,4)  NOT NULL CHECK (interest_rate >= 0 AND interest_rate <= 100),
    min_amount            numeric(20,2) NOT NULL CHECK (min_amount > 0),
    max_amount            numeric(20,2) NOT NULL,
    min_term              integer       NOT NULL CHECK (min_term >= 1),
    max_term              integer       NOT NULL CHECK (max_term <= 360),
    grace_months          integer       NOT NULL DEFAULT 0 CHECK (grace_months >= 0),
    fee_percent           numeric(7,4)  NOT NULL DEFAULT 0 CHECK (fee_percent >= 0 AND fee_percent <= 20),
    status                varchar(10)   NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRED')),
    created_at            timestamptz   NOT NULL DEFAULT now(),
    CHECK (max_amount >= min_amount), CHECK (max_term >= min_term), CHECK (grace_months < min_term)
);

CREATE SEQUENCE loan_number_seq START 5000001;

CREATE TABLE loans (
    id               uuid PRIMARY KEY,
    number           varchar(12)   NOT NULL UNIQUE,
    customer_id      uuid          NOT NULL REFERENCES customers (id),
    product_id       uuid          NOT NULL REFERENCES loan_products (id),
    branch_id        uuid          NOT NULL REFERENCES branches (id),
    account_id       uuid          NOT NULL REFERENCES accounts (id),     -- disbursed into, repaid from
    principal        numeric(20,2) NOT NULL CHECK (principal > 0),
    interest_rate    numeric(7,4)  NOT NULL,
    term_months      integer       NOT NULL,
    method           varchar(10)   NOT NULL,
    grace_months     integer       NOT NULL,
    fee              numeric(20,2) NOT NULL DEFAULT 0,
    purpose          varchar(200)  NOT NULL,
    status           varchar(12)   NOT NULL CHECK (status IN ('APPLIED', 'ACTIVE', 'CLOSED', 'REJECTED', 'WRITTEN_OFF')),
    disbursed_on     date,
    maturity_date    date,
    outstanding      numeric(20,2) NOT NULL DEFAULT 0 CHECK (outstanding >= 0),
    deferred_fee     numeric(20,2) NOT NULL DEFAULT 0 CHECK (deferred_fee >= 0),
    days_past_due    integer       NOT NULL DEFAULT 0,
    class            varchar(12)   NOT NULL DEFAULT 'NORMAL' REFERENCES loan_classes (code),
    provision        numeric(20,2) NOT NULL DEFAULT 0 CHECK (provision >= 0),
    closed_on        date,
    created_at       timestamptz   NOT NULL DEFAULT now(),
    created_by       uuid          NOT NULL REFERENCES staff (id),
    approved_by      uuid          REFERENCES staff (id),
    CONSTRAINT loans_four_eyes CHECK (approved_by IS NULL OR approved_by <> created_by)
);
CREATE INDEX loans_customer ON loans (customer_id);
CREATE INDEX loans_status ON loans (status);

CREATE TABLE loan_schedule (
    loan_id               uuid          NOT NULL REFERENCES loans (id),
    n                     integer       NOT NULL,
    due_date              date          NOT NULL,
    principal             numeric(20,2) NOT NULL CHECK (principal >= 0),
    interest              numeric(20,2) NOT NULL CHECK (interest >= 0),
    paid_principal        numeric(20,2) NOT NULL DEFAULT 0,
    paid_interest         numeric(20,2) NOT NULL DEFAULT 0,
    interest_recognised   boolean       NOT NULL DEFAULT false,
    fee_earned            boolean       NOT NULL DEFAULT false,
    PRIMARY KEY (loan_id, n),
    CHECK (paid_principal <= principal AND paid_interest <= interest)
);
CREATE INDEX loan_schedule_due ON loan_schedule (due_date);

-- What happened to a loan, each with its journal entry. Never changed.
CREATE TABLE loan_events (
    id          bigserial PRIMARY KEY,
    loan_id     uuid          NOT NULL REFERENCES loans (id),
    journal_id  bigint        NOT NULL REFERENCES journal_entries (id),
    kind        varchar(20)   NOT NULL,
    amount      numeric(20,2) NOT NULL,
    note        varchar(200),
    created_at  timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX loan_events_loan ON loan_events (loan_id, id);
CREATE TRIGGER loan_events_append_only BEFORE UPDATE OR DELETE ON loan_events FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, UPDATE ON loan_classes TO "${app_role}";
GRANT SELECT, INSERT, UPDATE ON loan_products, loans, loan_schedule TO "${app_role}";
GRANT SELECT, INSERT ON loan_events TO "${app_role}";
GRANT USAGE ON SEQUENCE loan_number_seq, loan_events_id_seq TO "${app_role}";
