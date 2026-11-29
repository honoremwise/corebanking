-- Cash: each branch's vault, tellers' tills, and every movement of cash. The vault and tills are counted here and
-- in the GL (1010 cash in vaults, 1020 cash in tellers' tills): the GL is the total of the branches' vaults and tills.
CREATE TABLE vaults (
    branch_id  uuid          PRIMARY KEY REFERENCES branches (id),
    balance    numeric(20,2) NOT NULL DEFAULT 0 CHECK (balance >= 0)
);

CREATE TABLE tills (
    id          uuid PRIMARY KEY,
    branch_id   uuid          NOT NULL REFERENCES branches (id),
    teller_id   uuid          NOT NULL REFERENCES staff (id),
    status      varchar(10)   NOT NULL CHECK (status IN ('OPENING', 'OPEN', 'CLOSING', 'CLOSED')),
    balance     numeric(20,2) NOT NULL DEFAULT 0 CHECK (balance >= 0),
    opened_on   date,
    opened_at   timestamptz   NOT NULL DEFAULT now(),
    closed_at   timestamptz,
    counted     numeric(20,2)
);
CREATE UNIQUE INDEX tills_one_per_teller ON tills (teller_id) WHERE status <> 'CLOSED';

CREATE TABLE cash_movements (
    id             bigserial PRIMARY KEY,
    branch_id      uuid          NOT NULL REFERENCES branches (id),
    till_id        uuid          REFERENCES tills (id),
    journal_id     bigint        NOT NULL REFERENCES journal_entries (id),
    kind           varchar(12)   NOT NULL CHECK (kind IN ('VAULT_IN', 'VAULT_OUT', 'TILL_OPEN', 'TILL_CLOSE', 'DEPOSIT', 'WITHDRAWAL', 'SHORTAGE', 'OVERAGE')),
    amount         numeric(20,2) NOT NULL CHECK (amount > 0),
    created_at     timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX cash_movements_till ON cash_movements (till_id, id);
CREATE TRIGGER cash_movements_append_only BEFORE UPDATE OR DELETE ON cash_movements FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, INSERT, UPDATE ON vaults, tills TO "${app_role}";
GRANT SELECT, INSERT ON cash_movements TO "${app_role}";
GRANT USAGE ON SEQUENCE cash_movements_id_seq TO "${app_role}";

-- Cash already in the GL's vault account (e.g. opening balances) belongs to the branch its entries were booked at.
INSERT INTO vaults (branch_id, balance)
SELECT e.branch_id, sum(l.debit - l.credit) FROM journal_lines l JOIN journal_entries e ON e.id = l.entry_id
JOIN gl_accounts g ON g.id = l.gl_account_id
WHERE g.code = '1010' AND e.branch_id IS NOT NULL GROUP BY e.branch_id HAVING sum(l.debit - l.credit) > 0;
