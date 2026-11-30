-- Overdrafts on current accounts (a credit manager approves), debit interest, excesses; and the single-obligor limit.

ALTER TABLE accounts
    ADD COLUMN overdraft_limit         numeric(20,2) NOT NULL DEFAULT 0 CHECK (overdraft_limit >= 0),
    ADD COLUMN overdraft_rate          numeric(7,4)  CHECK (overdraft_rate >= 0 AND overdraft_rate <= 100),
    ADD COLUMN overdraft_expiry        date,
    ADD COLUMN accrued_debit_interest  numeric(20,6) NOT NULL DEFAULT 0 CHECK (accrued_debit_interest >= 0),
    ADD COLUMN excess_since            date;

-- Most a bank may lend one customer (loans outstanding plus overdraft limits). BNR sets it as a share of core
-- capital: the bank keeps the amount here up to date.
ALTER TABLE bank_limits ADD COLUMN single_obligor_limit numeric(20,2) NOT NULL DEFAULT 2000000000 CHECK (single_obligor_limit > 0);

INSERT INTO transaction_codes (code, name) VALUES ('ODI', 'Overdraft interest');

-- Only an account that has been given an overdraft (so has a debit rate) may go below zero.
ALTER TABLE accounts DROP CONSTRAINT accounts_not_negative;
ALTER TABLE accounts ADD CONSTRAINT accounts_not_negative CHECK (balance >= 0 OR overdraft_rate IS NOT NULL);
