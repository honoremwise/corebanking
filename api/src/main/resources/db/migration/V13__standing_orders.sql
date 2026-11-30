-- Standing orders: a customer's instruction to move a fixed amount between accounts on a schedule.

CREATE TABLE standing_orders (
    id             uuid PRIMARY KEY,
    from_account   uuid          NOT NULL REFERENCES accounts (id),
    to_account     uuid          NOT NULL REFERENCES accounts (id),
    amount         numeric(20,2) NOT NULL CHECK (amount > 0),
    frequency      varchar(10)   NOT NULL CHECK (frequency IN ('WEEKLY', 'MONTHLY', 'QUARTERLY', 'YEARLY')),
    start_date     date          NOT NULL,
    end_date       date,
    next_date      date          NOT NULL,
    narrative      varchar(140)  NOT NULL,
    status         varchar(10)   NOT NULL CHECK (status IN ('PENDING', 'ACTIVE', 'ENDED', 'CANCELLED', 'REJECTED')),
    failed_since   date,         -- the due date being retried, while funds are short
    runs           integer       NOT NULL DEFAULT 0,
    created_at     timestamptz   NOT NULL DEFAULT now(),
    created_by     uuid          NOT NULL REFERENCES staff (id),
    approved_by    uuid          REFERENCES staff (id),
    cancelled_by   uuid          REFERENCES staff (id),
    CHECK (from_account <> to_account),
    CHECK (end_date IS NULL OR end_date >= start_date),
    CONSTRAINT standing_orders_four_eyes CHECK (approved_by IS NULL OR approved_by <> created_by)
);
CREATE INDEX standing_orders_due ON standing_orders (next_date) WHERE status = 'ACTIVE';
CREATE INDEX standing_orders_from ON standing_orders (from_account);

-- Each attempt: paid, or why not. Never changed.
CREATE TABLE standing_order_runs (
    id          bigserial PRIMARY KEY,
    order_id    uuid          NOT NULL REFERENCES standing_orders (id),
    due_date    date          NOT NULL,
    run_on      date          NOT NULL,
    outcome     varchar(30)   NOT NULL,   -- PAID or the reason (insufficient_funds, account_restricted...)
    created_at  timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX standing_order_runs_order ON standing_order_runs (order_id, id);
CREATE TRIGGER standing_order_runs_append_only BEFORE UPDATE OR DELETE ON standing_order_runs FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, INSERT, UPDATE ON standing_orders TO "${app_role}";
GRANT SELECT, INSERT ON standing_order_runs TO "${app_role}";
GRANT USAGE ON SEQUENCE standing_order_runs_id_seq TO "${app_role}";
