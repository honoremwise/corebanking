-- Cheques drawn on this bank: books issued on current accounts, stop payments, and on-us cheques paid into another
-- account here (or returned unpaid). Clearing with other banks needs the national switch and is not part of this.

INSERT INTO transaction_codes (code, name) VALUES ('CHQ', 'Cheque');

CREATE SEQUENCE cheque_number_seq START 100001;

CREATE TABLE cheque_books (
    id            uuid PRIMARY KEY,
    account_id    uuid         NOT NULL REFERENCES accounts (id),
    first_number  integer      NOT NULL,
    last_number   integer      NOT NULL,
    issued_on     date         NOT NULL,
    issued_by     uuid         NOT NULL REFERENCES staff (id),
    created_at    timestamptz  NOT NULL DEFAULT now(),
    CHECK (last_number >= first_number)
);
CREATE INDEX cheque_books_account ON cheque_books (account_id);

CREATE TABLE cheques (
    account_id      uuid          NOT NULL REFERENCES accounts (id),
    number          integer       NOT NULL,
    book_id         uuid          NOT NULL REFERENCES cheque_books (id),
    status          varchar(10)   NOT NULL DEFAULT 'UNUSED' CHECK (status IN ('UNUSED', 'PRESENTED', 'PAID', 'STOPPED', 'RETURNED')),
    amount          numeric(20,2),
    payee_account   uuid          REFERENCES accounts (id),
    journal_id      bigint        REFERENCES journal_entries (id),
    presented_on    date,
    reason          varchar(200),
    updated_by      uuid          REFERENCES staff (id),
    updated_at      timestamptz,
    PRIMARY KEY (account_id, number)
);
CREATE UNIQUE INDEX cheques_number ON cheques (number);
CREATE INDEX cheques_status ON cheques (status, presented_on);

GRANT SELECT, INSERT ON cheque_books TO "${app_role}";
GRANT SELECT, INSERT, UPDATE ON cheques TO "${app_role}";
GRANT USAGE ON SEQUENCE cheque_number_seq TO "${app_role}";
