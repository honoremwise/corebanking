-- Approval routes: for a kind of request, who may submit it and which levels approve it, chosen by amount and by
-- the branch it comes from. A request no route matches is approved as before (one level, by permission).

CREATE TABLE approval_routes (
    id            uuid PRIMARY KEY,
    kind          varchar(30)   NOT NULL,
    name          varchar(120)  NOT NULL,
    priority      integer       NOT NULL DEFAULT 100,      -- lower is tried first
    min_amount    numeric(20,2),                            -- in RWF; a request without an amount never matches a bounded route
    max_amount    numeric(20,2),
    branch_id     uuid          REFERENCES branches (id),   -- only requests made by staff of this branch
    submit_roles  text[]        NOT NULL DEFAULT '{}',      -- only holders of one of these roles may submit (empty: anyone allowed today)
    steps         text[]        NOT NULL,                   -- the role approving at each level, in order
    active        boolean       NOT NULL DEFAULT true,
    created_by    uuid          NOT NULL REFERENCES staff (id),
    created_at    timestamptz   NOT NULL DEFAULT now(),
    CHECK (cardinality(steps) BETWEEN 1 AND 5),
    CHECK (min_amount IS NULL OR max_amount IS NULL OR min_amount <= max_amount)
);
CREATE INDEX approval_routes_kind ON approval_routes (kind) WHERE active;

ALTER TABLE approvals
    ADD COLUMN route_id   uuid REFERENCES approval_routes (id),
    ADD COLUMN steps      text[],
    ADD COLUMN level      integer NOT NULL DEFAULT 0,
    ADD COLUMN amount     numeric(20,2),
    ADD COLUMN branch_id  uuid REFERENCES branches (id);

-- Each level approved on the way to the last one (the last is the approval row's own checker).
CREATE TABLE approval_decisions (
    approval_id   uuid          NOT NULL REFERENCES approvals (id),
    level         integer       NOT NULL,
    checker_id    uuid          NOT NULL REFERENCES staff (id),
    checker_name  varchar(120)  NOT NULL,
    role          varchar(40)   NOT NULL,
    decided_at    timestamptz   NOT NULL DEFAULT now(),
    PRIMARY KEY (approval_id, level)
);

GRANT SELECT, INSERT, UPDATE ON approval_routes TO "${app_role}";
GRANT SELECT, INSERT ON approval_decisions TO "${app_role}";
