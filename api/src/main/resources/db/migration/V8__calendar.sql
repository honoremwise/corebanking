-- The bank's calendar: which weekdays are working days, how far close of business may run ahead of the real date,
-- and how far back an entry may be value-dated. One row. Changed only through an authorised request.
CREATE TABLE bank_calendar (
    id              boolean      PRIMARY KEY DEFAULT true CHECK (id),
    working_days    varchar(13)  NOT NULL CHECK (working_days ~ '^[1-7](,[1-7]){0,6}$'),  -- ISO weekdays: 1 Monday .. 7 Sunday
    max_days_ahead  integer      NOT NULL CHECK (max_days_ahead BETWEEN 0 AND 10),
    back_value_days integer      NOT NULL CHECK (back_value_days BETWEEN 0 AND 365),
    updated_at      timestamptz  NOT NULL DEFAULT now()
);
INSERT INTO bank_calendar (working_days, max_days_ahead, back_value_days) VALUES ('1,2,3,4,5', 4, 30);

-- Dates that differ from the working week: public holidays (closed) and special working days (open).
CREATE TABLE calendar_days (
    day         date         PRIMARY KEY,
    kind        varchar(10)  NOT NULL CHECK (kind IN ('HOLIDAY', 'WORKING')),
    name        varchar(120) NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

GRANT SELECT, UPDATE ON bank_calendar TO "${app_role}";
GRANT SELECT, INSERT, DELETE ON calendar_days TO "${app_role}";
