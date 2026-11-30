-- Interest refinements: tiered rates (by level or by band), the history of every product's rates, and withholding
-- tax on interest paid to customers (a rate the bank sets; exempt customers pay none), owed to RRA on GL 2410.

ALTER TABLE products ADD COLUMN tier_method varchar(5) NOT NULL DEFAULT 'NONE' CHECK (tier_method IN ('NONE', 'LEVEL', 'BAND'));

-- LEVEL: the whole balance earns the rate of the highest tier it reaches. BAND: each slice of the balance earns its tier's rate.
CREATE TABLE product_interest_tiers (
    product_id    uuid          NOT NULL REFERENCES products (id),
    from_balance  numeric(20,2) NOT NULL CHECK (from_balance >= 0),
    rate          numeric(7,4)  NOT NULL CHECK (rate >= 0 AND rate <= 100),
    PRIMARY KEY (product_id, from_balance)
);

-- Every rate a product has had, from the day it was approved. Never changed.
CREATE TABLE product_rate_history (
    id            bigserial PRIMARY KEY,
    product_id    uuid          NOT NULL REFERENCES products (id),
    effective_on  date          NOT NULL,
    rate          numeric(7,4)  NOT NULL,
    tier_method   varchar(5)    NOT NULL,
    tiers         text          NOT NULL DEFAULT '[]',
    created_at    timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX product_rate_history_product ON product_rate_history (product_id, id);
CREATE TRIGGER product_rate_history_append_only BEFORE UPDATE OR DELETE ON product_rate_history FOR EACH ROW EXECUTE FUNCTION forbid_change();
INSERT INTO product_rate_history (product_id, effective_on, rate, tier_method)
SELECT id, created_at::date, interest_rate, 'NONE' FROM products;

-- A year's interest on a balance: the account's own rate if it has one, else the product's rate or tiers.
CREATE FUNCTION interest_a_year(uuid, varchar, numeric, numeric, numeric) RETURNS numeric LANGUAGE sql STABLE AS $$
    SELECT CASE
        WHEN $3 IS NOT NULL OR $2 = 'NONE' THEN $5 * coalesce($3, $4) / 100
        WHEN $2 = 'LEVEL' THEN $5 * coalesce((SELECT t.rate FROM product_interest_tiers t WHERE t.product_id = $1 AND t.from_balance <= $5
                                               ORDER BY t.from_balance DESC LIMIT 1), 0) / 100
        ELSE coalesce((SELECT sum(greatest(least($5, coalesce(t.upto, $5)) - t.from_balance, 0) * t.rate)
                       FROM (SELECT from_balance, rate, lead(from_balance) OVER (ORDER BY from_balance) AS upto
                             FROM product_interest_tiers WHERE product_id = $1) t), 0) / 100
    END
$$;

INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
SELECT gen_random_uuid(), '2410', 'Withholding tax payable (RRA)', 'LIABILITY', 'RWF', id, true, true FROM gl_accounts WHERE code = '2'
ON CONFLICT (code) DO NOTHING;

ALTER TABLE bank_limits ADD COLUMN withholding_tax_percent numeric(5,2) NOT NULL DEFAULT 15 CHECK (withholding_tax_percent BETWEEN 0 AND 100);
ALTER TABLE customers ADD COLUMN tax_exempt boolean NOT NULL DEFAULT false;

-- Tax withheld on each interest payment, for the return to RRA. Never changed.
CREATE TABLE withholding_tax (
    id             bigserial PRIMARY KEY,
    account_id     uuid          NOT NULL REFERENCES accounts (id),
    journal_id     bigint        NOT NULL REFERENCES journal_entries (id),
    business_date  date          NOT NULL,
    currency       char(3)       NOT NULL,
    gross          numeric(20,2) NOT NULL,
    tax            numeric(20,2) NOT NULL,
    tax_rwf        numeric(20,2) NOT NULL
);
CREATE INDEX withholding_tax_date ON withholding_tax (business_date);
CREATE TRIGGER withholding_tax_append_only BEFORE UPDATE OR DELETE ON withholding_tax FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, INSERT, DELETE ON product_interest_tiers TO "${app_role}";
GRANT SELECT, INSERT ON product_rate_history, withholding_tax TO "${app_role}";
GRANT USAGE ON SEQUENCE product_rate_history_id_seq, withholding_tax_id_seq TO "${app_role}";
