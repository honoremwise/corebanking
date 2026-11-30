-- Anti-money-laundering monitoring: rules (thresholds compliance sets with a second officer), alerts raised at close of
-- business from the day's account entries, their review, and the periodic KYC review of customers.

CREATE TABLE aml_rules (
    code         varchar(30)   PRIMARY KEY,
    name         varchar(120)  NOT NULL,
    description  varchar(400)  NOT NULL,
    threshold    numeric(20,2) NOT NULL CHECK (threshold > 0),
    enabled      boolean       NOT NULL DEFAULT true
);
INSERT INTO aml_rules (code, name, description, threshold) VALUES
    ('LARGE_CASH', 'Large cash transaction', 'A single cash deposit or withdrawal at or above the threshold (also the cash transaction report).', 10000000),
    ('STRUCTURING', 'Possible structuring', 'Three or more cash deposits in a day, each below the large-cash threshold, adding up to at least this.', 5000000),
    ('HIGH_RISK', 'High-risk customer activity', 'A movement at or above the threshold on the account of a high-risk or politically exposed customer.', 1000000),
    ('TURNOVER', 'Turnover above the profile', 'Credits this month above three times the customer''s declared monthly turnover, and at least this amount.', 2000000),
    ('PASS_THROUGH', 'Funds passing through', 'Money credited and mostly (90% or more) taken out again within two days, at least this amount.', 5000000);

CREATE SEQUENCE aml_alert_seq START 1001;

CREATE TABLE aml_alerts (
    id             uuid PRIMARY KEY,
    number         varchar(12)   NOT NULL UNIQUE,
    rule           varchar(30)   NOT NULL REFERENCES aml_rules (code),
    customer_id    uuid          NOT NULL REFERENCES customers (id),
    account_id     uuid          REFERENCES accounts (id),
    business_date  date          NOT NULL,
    amount         numeric(20,2) NOT NULL,
    details        varchar(400)  NOT NULL,
    status         varchar(10)   NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED', 'REPORTED')),
    outcome_note   varchar(400),
    str_reference  varchar(60),
    decided_by     uuid          REFERENCES staff (id),
    decided_at     timestamptz,
    created_at     timestamptz   NOT NULL DEFAULT now(),
    UNIQUE (rule, account_id, business_date)
);
CREATE INDEX aml_alerts_open ON aml_alerts (status, business_date);
CREATE INDEX aml_alerts_customer ON aml_alerts (customer_id);

ALTER TABLE customers ADD COLUMN last_kyc_review date;

-- Each completed KYC review. Never changed.
CREATE TABLE kyc_reviews (
    id           bigserial PRIMARY KEY,
    customer_id  uuid          NOT NULL REFERENCES customers (id),
    reviewed_on  date          NOT NULL,
    risk_rating  varchar(6)    NOT NULL,
    next_due     date          NOT NULL,
    note         varchar(400)  NOT NULL,
    reviewed_by  uuid          NOT NULL REFERENCES staff (id),
    created_at   timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX kyc_reviews_customer ON kyc_reviews (customer_id, id);
CREATE TRIGGER kyc_reviews_append_only BEFORE UPDATE OR DELETE ON kyc_reviews FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, UPDATE ON aml_rules TO "${app_role}";
GRANT SELECT, INSERT, UPDATE ON aml_alerts TO "${app_role}";
GRANT SELECT, INSERT ON kyc_reviews TO "${app_role}";
GRANT USAGE ON SEQUENCE aml_alert_seq, kyc_reviews_id_seq TO "${app_role}";
