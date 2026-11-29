-- Customers (individuals and companies) and their KYC: identity, address, source of funds, politically exposed
-- persons (PEP), beneficial owners of companies, a risk rating and the date their KYC is due for review.
-- A customer is opened by one person and approved by compliance (another person) before it can be used.

CREATE SEQUENCE customer_number_seq;

CREATE TABLE customers (
    id                        uuid PRIMARY KEY,
    number                    varchar(12)  NOT NULL UNIQUE,          -- C00000001: what staff and customers quote
    type                      varchar(10)  NOT NULL CHECK (type IN ('INDIVIDUAL', 'COMPANY')),
    status                    varchar(10)  NOT NULL CHECK (status IN ('PENDING', 'ACTIVE', 'REJECTED', 'CLOSED')),
    display_name              varchar(200) NOT NULL,
    branch_id                 uuid         NOT NULL REFERENCES branches (id),

    -- Individuals
    first_name                varchar(80),
    last_name                 varchar(80),
    other_names               varchar(120),
    date_of_birth             date,
    gender                    char(1) CHECK (gender IN ('F', 'M')),
    nationality               char(2),
    id_type                   varchar(20) CHECK (id_type IN ('NATIONAL_ID', 'PASSPORT', 'REFUGEE_ID')),
    id_number                 varchar(30),
    id_expiry                 date,
    occupation                varchar(120),
    employer                  varchar(120),

    -- Companies
    legal_name                varchar(200),
    trading_name              varchar(200),
    registration_number       varchar(30),                           -- RDB company code
    tin                       varchar(20),                           -- RRA tax identification number
    incorporation_date        date,
    industry                  varchar(120),

    -- Both
    phone                     varchar(20),
    email                     varchar(254),
    country                   char(2)      NOT NULL DEFAULT 'RW',
    province                  varchar(60),
    district                  varchar(60),
    sector                    varchar(60),
    cell                      varchar(60),
    village                   varchar(60),
    street                    varchar(200),
    source_of_funds           varchar(200) NOT NULL,
    expected_monthly_turnover numeric(20,2) CHECK (expected_monthly_turnover >= 0),
    pep                       boolean      NOT NULL DEFAULT false,
    pep_details               varchar(300),
    risk_rating               varchar(6)   NOT NULL CHECK (risk_rating IN ('LOW', 'MEDIUM', 'HIGH')),
    risk_reasons              jsonb        NOT NULL DEFAULT '[]',
    kyc_review_due            date,

    created_at                timestamptz  NOT NULL DEFAULT now(),
    created_by                uuid         NOT NULL REFERENCES staff (id),
    approved_at               timestamptz,
    approved_by               uuid REFERENCES staff (id),
    rejection_reason          varchar(300),

    CONSTRAINT customers_four_eyes CHECK (approved_by IS NULL OR approved_by <> created_by),
    CONSTRAINT customers_individual CHECK (type <> 'INDIVIDUAL' OR (first_name IS NOT NULL AND last_name IS NOT NULL
        AND date_of_birth IS NOT NULL AND nationality IS NOT NULL AND id_type IS NOT NULL AND id_number IS NOT NULL)),
    CONSTRAINT customers_company CHECK (type <> 'COMPANY' OR (legal_name IS NOT NULL AND registration_number IS NOT NULL))
);

-- One customer per identity document, and per registered company, among customers being opened or open.
CREATE UNIQUE INDEX customers_one_per_document ON customers (id_type, id_number)
    WHERE type = 'INDIVIDUAL' AND status IN ('PENDING', 'ACTIVE');
CREATE UNIQUE INDEX customers_one_per_company ON customers (registration_number)
    WHERE type = 'COMPANY' AND status IN ('PENDING', 'ACTIVE');
CREATE INDEX customers_name ON customers (lower(display_name));
CREATE INDEX customers_status ON customers (status, created_at DESC);

-- The natural persons who own or control a company (25% or more, or control by other means).
CREATE TABLE beneficial_owners (
    id                 uuid PRIMARY KEY,
    customer_id        uuid         NOT NULL REFERENCES customers (id),
    full_name          varchar(160) NOT NULL,
    nationality        char(2)      NOT NULL,
    id_type            varchar(20)  NOT NULL CHECK (id_type IN ('NATIONAL_ID', 'PASSPORT', 'REFUGEE_ID')),
    id_number          varchar(30)  NOT NULL,
    date_of_birth      date,
    ownership_percent  numeric(5,2) NOT NULL CHECK (ownership_percent > 0 AND ownership_percent <= 100),
    pep                boolean      NOT NULL DEFAULT false
);
CREATE INDEX beneficial_owners_customer ON beneficial_owners (customer_id);

GRANT SELECT, INSERT, UPDATE ON customers TO "${app_role}";
GRANT SELECT, INSERT ON beneficial_owners TO "${app_role}";
GRANT USAGE ON SEQUENCE customer_number_seq TO "${app_role}";
