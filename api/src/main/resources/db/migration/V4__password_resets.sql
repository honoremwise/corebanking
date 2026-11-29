-- Password reset by email. Only a SHA-256 hash of each link's token is kept, so the table cannot be used to reset
-- anyone's password. A link works once, for 30 minutes; asking again cancels the earlier link.
CREATE TABLE password_resets (
    id          uuid PRIMARY KEY,
    staff_id    uuid         NOT NULL REFERENCES staff (id),
    token_hash  char(64)     NOT NULL UNIQUE,
    created_at  timestamptz  NOT NULL,
    expires_at  timestamptz  NOT NULL,
    used_at     timestamptz,
    ip          varchar(64)
);
CREATE INDEX password_resets_staff ON password_resets (staff_id, created_at DESC);

GRANT SELECT, INSERT, UPDATE ON password_resets TO "${app_role}";
