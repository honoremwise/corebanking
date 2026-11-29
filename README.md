# Nezal Corebanking

Core banking for a commercial bank: double-entry general ledger, maker-checker approvals, staff with
authenticator sign-in, audit log, business date. Customers and KYC, deposit accounts, tellers and loans follow in
the next phases (see the plan below).

**This is a demonstration.** The bank, its branches, staff and balances are made up. It holds no real money and has
not been reviewed or approved by the National Bank of Rwanda (BNR).

## Built around

- **BNR Regulation No. 49/2022 on outsourcing**: a hosted core can be outsourcing that BNR must be told about or
  approve. Each bank runs its own installation, on its own servers or an approved cloud in Rwanda.
- **BNR Regulation No. 50/2022 on cyber security**: staff sign in with a password and an authenticator app; five
  wrong attempts lock the account; every action is in the audit log.
- **Law Nº 058/2021 on personal data**: customer data stays in Rwanda (the database lives with the bank).
- **Double entry, never edited**: every movement of money is a balanced journal entry. The database refuses to
  change or delete journal and audit rows, and refuses an entry that does not balance; mistakes are reversed.
  The server signs in to the database as its own role (`corebanking_app`), which can only read and add those
  rows; migrations run separately as the owner of the tables. The server refuses to start with a login that could
  change history. Value dates go back at most 30 days (`CORE_MAX_BACK_VALUE_DAYS`).
- **Separation of duties**: administrators and internal auditors hold no other role.
- **Nobody knows another person's password**: a new member of staff gets a welcome email with a link to choose their
  own password (3 days); a forgotten one gets a reset link (from "Forgot your password?", or sent by an
  administrator). `CORE_STAFF_EMAIL_DOMAIN=bank.rw` keeps staff addresses to the bank's own mailboxes. Only the
  very first administrator, made on the server with `create-admin`, types a password.
- **Maker-checker**: manual journals and reversals are posted only when a second finance officer approves them.

## Run it

Needs Docker. From this folder:

1. `cp .env.example .env`, then fill in `.env`: run `openssl rand -base64 32` three times, for
   `CORE_DB_OWNER_PASSWORD`, `CORE_DB_PASSWORD` and `CORE_SECRET_KEY`. Set `CORE_SECURE_COOKIES=false` while you use
   `http://localhost`.
2. `docker compose up -d --build` (the `migrate` service updates the database, then the server starts)
3. Create the first administrator (there are no default accounts; you type the password):
   `docker compose exec api java -jar /app/app.jar create-admin --username=jdoe --name="Jane Doe"`
4. Optional demo data (branches, staff, opening balances; you type one password for the demo staff):
   `docker compose exec api java -jar /app/app.jar seed-demo`
5. Open http://localhost:8088 and sign in. The first time, scan the code with an authenticator app
   (Google Authenticator, Microsoft Authenticator, Authy...).

Forgotten password: "Forgot your password?" on the sign-in page emails a link that works once, for 30 minutes,
to the address on the staff record. The demo sends every email to Mailpit: read them at http://localhost:8025.
The new password still needs the authenticator code to sign in.

No phone with you: after the password, "Send a code to my email instead" emails a six-digit code (10 minutes,
three tries) that replaces the authenticator code. It is refused for 24 hours after a password reset by email, so
the mailbox alone never gets anyone in. `CORE_EMAIL_CODES=false` turns codes by email off (authenticator only).

Demo staff (after step 4), one password for all: `finance.maker` and `finance.checker` (journals, products, charges;
one asks, the other approves), `operations` (close of business, calendar), `auditor` (reads everything),
`customer.service` and `compliance` (customers, accounts), `branch.manager` (approves accounts, large transfers,
closures, reversals, vault cash), `head.teller` and `teller` (vault, tills, cash). Demo data: customers, Rwanda's
holidays, three products with their charges, and funded accounts.

Upgrading an installation made before the application role existed: its database was created without
`corebanking_app`. Add `CORE_DB_OWNER_PASSWORD` to `.env` (the old `CORE_DB_PASSWORD` value, which was the owner's) and a
new `CORE_DB_PASSWORD`, create the login once with
`docker compose exec db psql -U corebanking -c "CREATE ROLE corebanking_app LOGIN PASSWORD '<new CORE_DB_PASSWORD>'"`,
then `docker compose up -d --build`.

## Dates and close of business

- **Processing date**: the bank's working day; every entry is booked on it. **System date**: the real date, never
  moved; every record also keeps when it really happened. Both are shown at the top of every screen.
- **Close of business** (Operations → Close of business) closes the processing date, runs the end-of-day jobs and opens
  the next working day of the bank's calendar: the working week (any days, Saturday and Sunday included), public
  holidays and special working days. Every calendar change waits for a second operations officer.
- Close of business may run **ahead of the system date** (before a long weekend) up to a set number of days, with a
  second operations officer's approval. A closed day is never reopened: going back is done with value dates, up to a
  set number of days.
- `seed-demo` loads Rwanda's public holidays for this year and next (add Eid al-Fitr and Eid al-Adha when announced).

**Test mode** (for trying things, never for a real bank): set `CORE_TEST_MODE=true` in `.env`, then
`docker compose up -d`. Operations can move the processing date forward any distance in one go (close of business
runs for every day on the way), and `docker compose run --rm migrate reset-demo` wipes everything and seeds the demo
again. Without test mode, reset-demo refuses and changes nothing.

## Layout

- `api/`: Spring Boot 3, Java 21, PostgreSQL, Flyway migrations (`api/src/main/resources/db/migration`).
- `web/`: Angular back office.
- CI (GitHub Actions) builds both and runs the API tests against PostgreSQL.

## Plan

1. Foundation: staff, roles, branches, sign-in with authenticator, audit log, chart of accounts, posting engine,
   business date. (this)
2. Customers and KYC: individuals and companies, national ID, beneficial owners, PEP flag, risk rating, documents.
3. Accounts and deposits: current, savings and fixed-deposit products; holds; transfers; statements.
4. Tellers and branches: tills, vault, cash in and out, balancing.
5. End of day: interest, fees, dormancy; trial balance and balance sheet.
6. Loans: products, approval, disbursement, schedules, repayments, arrears, classification and provisioning.
