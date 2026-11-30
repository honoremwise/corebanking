-- Loan products may name their own GLs (left empty: the bank's lending GLs) and their own classes and provision
-- rates (none: the bank-wide classes).

ALTER TABLE loan_products
    ADD COLUMN loans_gl_id               uuid REFERENCES gl_accounts (id),
    ADD COLUMN interest_receivable_gl_id uuid REFERENCES gl_accounts (id),
    ADD COLUMN interest_income_gl_id     uuid REFERENCES gl_accounts (id),
    ADD COLUMN fee_income_gl_id          uuid REFERENCES gl_accounts (id),
    ADD COLUMN deferred_fee_gl_id        uuid REFERENCES gl_accounts (id),
    ADD COLUMN provision_gl_id           uuid REFERENCES gl_accounts (id),
    ADD COLUMN provision_expense_gl_id   uuid REFERENCES gl_accounts (id),
    ADD COLUMN suspense_gl_id            uuid REFERENCES gl_accounts (id);

CREATE TABLE loan_product_classes (
    product_id         uuid         NOT NULL REFERENCES loan_products (id),
    code               varchar(12)  NOT NULL REFERENCES loan_classes (code),
    min_days_past_due  integer      NOT NULL CHECK (min_days_past_due >= 0),
    provision_percent  numeric(5,2) NOT NULL CHECK (provision_percent BETWEEN 0 AND 100),
    PRIMARY KEY (product_id, code)
);

GRANT SELECT, INSERT, DELETE ON loan_product_classes TO "${app_role}";
