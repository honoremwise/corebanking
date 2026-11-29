#!/bin/sh
# Runs once, when the database is first created: the application's own login, which migrations then grant
# read-and-add rights to (see api/src/main/resources/db/migration/V3__application_role.sql).
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" -v pw="$CORE_DB_PASSWORD" <<'SQL'
CREATE ROLE corebanking_app LOGIN PASSWORD :'pw';
SQL
