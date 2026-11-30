-- Collateral and guarantors on loans; restructured loans; the compliance watch list and its matches.

CREATE TABLE loan_collateral (
    id                     uuid PRIMARY KEY,
    loan_id                uuid          NOT NULL REFERENCES loans (id),
    kind                   varchar(12)   NOT NULL CHECK (kind IN ('LAND', 'BUILDING', 'VEHICLE', 'EQUIPMENT', 'DEPOSIT', 'GUARANTEE', 'OTHER')),
    description            varchar(300)  NOT NULL,
    value                  numeric(20,2) NOT NULL CHECK (value > 0),
    valued_on              date,
    reference              varchar(100),            -- title deed / UPI, registration plate, valuation report...
    guarantor_customer_id  uuid          REFERENCES customers (id),
    guarantor_name         varchar(200),
    account_id             uuid          REFERENCES accounts (id),   -- a deposit held as security (a lien: a hold on it)
    hold_id                uuid          REFERENCES holds (id),
    status                 varchar(10)   NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RELEASED')),
    created_by             uuid          NOT NULL REFERENCES staff (id),
    created_at             timestamptz   NOT NULL DEFAULT now(),
    released_by            uuid          REFERENCES staff (id),
    released_at            timestamptz
);
CREATE INDEX loan_collateral_loan ON loan_collateral (loan_id);

ALTER TABLE loans
    ADD COLUMN restructured       boolean NOT NULL DEFAULT false,
    ADD COLUMN restructured_on    date,
    ADD COLUMN restructure_count  integer NOT NULL DEFAULT 0;
ALTER TABLE loan_snapshots ADD COLUMN restructured boolean NOT NULL DEFAULT false;

CREATE TABLE watchlist (
    id          uuid PRIMARY KEY,
    name        varchar(200)  NOT NULL,
    aliases     varchar(1000),               -- other names, separated by ;
    kind        varchar(10)   NOT NULL CHECK (kind IN ('SANCTIONS', 'PEP', 'INTERNAL')),
    source      varchar(100)  NOT NULL,      -- e.g. UN Security Council, FIU notice, internal decision
    reference   varchar(100),
    active      boolean       NOT NULL DEFAULT true,
    created_by  uuid          NOT NULL REFERENCES staff (id),
    created_at  timestamptz   NOT NULL DEFAULT now()
);

-- Each customer matched to an entry once; the alert raised for it.
CREATE TABLE watchlist_hits (
    customer_id  uuid  NOT NULL REFERENCES customers (id),
    entry_id     uuid  NOT NULL REFERENCES watchlist (id),
    first_seen   date  NOT NULL,
    alert_id     uuid  REFERENCES aml_alerts (id),
    PRIMARY KEY (customer_id, entry_id)
);

INSERT INTO aml_rules (code, name, description, threshold) VALUES
    ('WATCHLIST', 'Watch list match', 'The customer''s name matches an entry of the watch list (sanctions, PEP or internal).', 1);

GRANT SELECT, INSERT, UPDATE ON loan_collateral, watchlist TO "${app_role}";
GRANT SELECT, INSERT, UPDATE ON watchlist_hits TO "${app_role}";
