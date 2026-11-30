-- For the BNR returns: each loan's economic sector, and the risk weights used for the capital adequacy estimate.

ALTER TABLE loans ADD COLUMN sector varchar(20) NOT NULL DEFAULT 'OTHER' CHECK (sector IN ('AGRICULTURE', 'MINING', 'MANUFACTURING',
    'ENERGY_WATER', 'CONSTRUCTION', 'TRADE', 'HOTELS', 'TRANSPORT', 'FINANCIAL', 'REAL_ESTATE', 'PUBLIC', 'PERSONAL', 'OTHER'));

-- Share of each asset GL counted in risk-weighted assets (a GL not listed counts in full). The bank keeps these in line
-- with BNR's capital regulation; these are a starting point.
CREATE TABLE risk_weights (
    gl_code  varchar(20)  PRIMARY KEY,
    percent  numeric(5,2) NOT NULL CHECK (percent BETWEEN 0 AND 1250)
);
INSERT INTO risk_weights (gl_code, percent) VALUES
    ('1010', 0), ('1020', 0), ('1100', 0), ('1300', 0), ('1200', 20);
INSERT INTO risk_weights (gl_code, percent) SELECT code, 20 FROM gl_accounts WHERE code LIKE '1210-%';
INSERT INTO risk_weights (gl_code, percent) SELECT code, 0 FROM gl_accounts WHERE code LIKE '1950-%' OR code LIKE '1951-%';

GRANT SELECT ON risk_weights TO "${app_role}";
