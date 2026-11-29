-- Foundation: branches, staff and their roles, the audit log, the business date, the chart of accounts,
-- the journal (double entry, append-only) and approvals (maker-checker).

-- Rows of the journal and the audit log are never changed or removed: a mistake is corrected by a new entry.
CREATE FUNCTION forbid_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: rows are never changed or deleted', TG_TABLE_NAME;
END
$$;

CREATE TABLE branches (
    id          uuid PRIMARY KEY,
    code        varchar(10)  NOT NULL UNIQUE,
    name        varchar(120) NOT NULL,
    active      boolean      NOT NULL DEFAULT true,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

CREATE TABLE staff (
    id                    uuid PRIMARY KEY,
    username              varchar(40)  NOT NULL UNIQUE,
    full_name             varchar(120) NOT NULL,
    email                 varchar(254),
    branch_id             uuid REFERENCES branches (id),
    password_hash         varchar(200) NOT NULL,
    must_change_password  boolean      NOT NULL DEFAULT true,
    mfa_secret            varchar(200),            -- encrypted with the installation's secret key
    mfa_enabled           boolean      NOT NULL DEFAULT false,
    last_totp_step        bigint       NOT NULL DEFAULT 0,   -- a code is never accepted twice
    active                boolean      NOT NULL DEFAULT true,
    failed_logins         integer      NOT NULL DEFAULT 0,
    locked_until          timestamptz,
    session_version       integer      NOT NULL DEFAULT 0,   -- raised to sign the person out everywhere
    last_login_at         timestamptz,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    created_by            varchar(40)  NOT NULL,
    CONSTRAINT staff_username_format CHECK (username ~ '^[a-z0-9._-]{3,40}$')
);

CREATE TABLE staff_roles (
    staff_id  uuid        NOT NULL REFERENCES staff (id) ON DELETE CASCADE,
    role      varchar(20) NOT NULL,
    PRIMARY KEY (staff_id, role)
);

CREATE TABLE audit_log (
    id          bigserial PRIMARY KEY,
    at          timestamptz  NOT NULL DEFAULT now(),
    staff_id    uuid,
    username    varchar(40),
    action      varchar(60)  NOT NULL,
    entity      varchar(40),
    entity_id   varchar(60),
    details     jsonb        NOT NULL DEFAULT '{}',
    ip          varchar(64)
);
CREATE INDEX audit_log_at ON audit_log (at DESC);
CREATE INDEX audit_log_entity ON audit_log (entity, entity_id);
CREATE TRIGGER audit_log_append_only BEFORE UPDATE OR DELETE ON audit_log FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER audit_log_no_truncate BEFORE TRUNCATE ON audit_log FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- The bank's business date: the day transactions are booked on. Only one is open at a time.
CREATE TABLE business_dates (
    business_date  date        PRIMARY KEY,
    status         varchar(10) NOT NULL CHECK (status IN ('OPEN', 'CLOSING', 'CLOSED')),
    opened_at      timestamptz NOT NULL DEFAULT now(),
    closed_at      timestamptz,
    closed_by      varchar(40)
);
CREATE UNIQUE INDEX business_dates_one_open ON business_dates ((true)) WHERE status <> 'CLOSED';

CREATE TABLE gl_accounts (
    id          uuid PRIMARY KEY,
    code        varchar(20)  NOT NULL UNIQUE,
    name        varchar(120) NOT NULL,
    type        varchar(10)  NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    currency    char(3)      NOT NULL,
    parent_id   uuid REFERENCES gl_accounts (id),
    postable    boolean      NOT NULL,             -- headings group accounts and take no entries
    manual_posting boolean   NOT NULL DEFAULT true, -- false: only the system posts here (e.g. customer accounts)
    active      boolean      NOT NULL DEFAULT true,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

CREATE SEQUENCE journal_ref_seq;

CREATE TABLE journal_entries (
    id             bigserial PRIMARY KEY,
    ref            varchar(30)  NOT NULL UNIQUE,
    business_date  date         NOT NULL REFERENCES business_dates (business_date),
    value_date     date         NOT NULL,
    posted_at      timestamptz  NOT NULL DEFAULT now(),
    narrative      varchar(300) NOT NULL,
    source         varchar(20)  NOT NULL,          -- MANUAL, REVERSAL, and later TELLER, TRANSFER, EOD, LOAN...
    branch_id      uuid REFERENCES branches (id),
    maker_id       uuid NOT NULL REFERENCES staff (id),
    checker_id     uuid REFERENCES staff (id),
    reversal_of    bigint REFERENCES journal_entries (id),
    CONSTRAINT journal_maker_is_not_checker CHECK (checker_id IS NULL OR checker_id <> maker_id)
);
CREATE UNIQUE INDEX journal_reversed_once ON journal_entries (reversal_of) WHERE reversal_of IS NOT NULL;
CREATE INDEX journal_entries_date ON journal_entries (business_date);

CREATE TABLE journal_lines (
    id             bigserial PRIMARY KEY,
    entry_id       bigint        NOT NULL REFERENCES journal_entries (id),
    gl_account_id  uuid          NOT NULL REFERENCES gl_accounts (id),
    currency       char(3)       NOT NULL,
    debit          numeric(20,2) NOT NULL DEFAULT 0,
    credit         numeric(20,2) NOT NULL DEFAULT 0,
    narrative      varchar(300),
    CONSTRAINT journal_line_one_side CHECK ((debit > 0 AND credit = 0) OR (credit > 0 AND debit = 0))
);
CREATE INDEX journal_lines_entry ON journal_lines (entry_id);
CREATE INDEX journal_lines_account ON journal_lines (gl_account_id);

CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON journal_entries FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER journal_entries_no_truncate BEFORE TRUNCATE ON journal_entries FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();
CREATE TRIGGER journal_lines_append_only BEFORE UPDATE OR DELETE ON journal_lines FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER journal_lines_no_truncate BEFORE TRUNCATE ON journal_lines FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- Checked when the transaction commits: every entry has two lines or more, and balances in each currency.
CREATE FUNCTION check_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM journal_lines WHERE entry_id = NEW.entry_id) < 2 THEN
        RAISE EXCEPTION 'journal entry % has fewer than two lines', NEW.entry_id;
    END IF;
    IF EXISTS (SELECT 1 FROM journal_lines WHERE entry_id = NEW.entry_id
               GROUP BY currency HAVING sum(debit) <> sum(credit)) THEN
        RAISE EXCEPTION 'journal entry % does not balance', NEW.entry_id;
    END IF;
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER journal_lines_balanced AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_entry_balanced();

-- Maker-checker: a change waits here until a second person approves it.
CREATE TABLE approvals (
    id            uuid PRIMARY KEY,
    kind          varchar(30)  NOT NULL,
    summary       varchar(300) NOT NULL,
    payload       jsonb        NOT NULL,
    status        varchar(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    maker_id      uuid         NOT NULL REFERENCES staff (id),
    maker_name    varchar(120) NOT NULL,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    checker_id    uuid REFERENCES staff (id),
    checker_name  varchar(120),
    decided_at    timestamptz,
    reason        varchar(300),
    result_ref    varchar(60),
    CONSTRAINT approvals_four_eyes CHECK (checker_id IS NULL OR checker_id <> maker_id)
);
CREATE INDEX approvals_pending ON approvals (status, created_at);
