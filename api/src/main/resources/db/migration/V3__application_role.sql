-- The application signs in to the database as its own role, never as the owner of the tables.
-- The owner (who runs these migrations) could disable the append-only triggers or drop the tables; the
-- application's role can only read and add rows to the journal and the audit log, and cannot alter any table.
-- ${app_role} is the application's login (CORE_DB_USER, corebanking_app by default).

-- Normally created with a password when the database is set up (db/init, or by the DBA). Created here without a
-- login only so that the grants below never fail; the application cannot sign in until it is given a password.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '${app_role}') THEN
        CREATE ROLE "${app_role}" NOLOGIN;
    END IF;
END
$$;

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM "${app_role}";
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM "${app_role}";
REVOKE CREATE ON SCHEMA public FROM "${app_role}";
GRANT USAGE ON SCHEMA public TO "${app_role}";

-- History: read and add, never change or remove.
GRANT SELECT, INSERT ON journal_entries, journal_lines, audit_log TO "${app_role}";

-- Records the application keeps up to date.
GRANT SELECT, INSERT, UPDATE ON branches, staff, business_dates, gl_accounts, approvals TO "${app_role}";
GRANT SELECT, INSERT, DELETE ON staff_roles TO "${app_role}";

GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO "${app_role}";

-- Each later migration grants what the application needs on the tables it adds: nothing is granted by default.
