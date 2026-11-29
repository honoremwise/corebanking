# Core banking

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
- **Maker-checker**: manual journals and reversals are posted only when a second finance officer approves them.

## Run it

Needs Docker. From this folder:

1. `cp .env.example .env`, then fill in `.env`: run `openssl rand -base64 32` twice, once for `CORE_DB_PASSWORD` and
   once for `CORE_SECRET_KEY`. Set `CORE_SECURE_COOKIES=false` while you use `http://localhost`.
2. `docker compose up -d --build`
3. Create the first administrator (there are no default accounts; you type the password):
   `docker compose exec api java -jar /app/app.jar create-admin --username=jdoe --name="Jane Doe"`
4. Optional demo data (branches, staff, opening balances; you type one password for the demo staff):
   `docker compose exec api java -jar /app/app.jar seed-demo`
5. Open http://localhost:8088 and sign in. The first time, scan the code with an authenticator app
   (Google Authenticator, Microsoft Authenticator, Authy...).

Demo staff (after step 4): `finance.maker` and `finance.checker` (one requests a journal, the other approves it),
`operations` (closes the business day), `auditor` (reads everything).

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
