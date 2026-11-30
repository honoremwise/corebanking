/** What each refusal from the core means, in plain words. */
const MESSAGES: Record<string, string> = {
  invalid_login: 'That username and password do not match.',
  locked: 'Too many wrong attempts: this account is locked for 15 minutes. An administrator can unlock it sooner.',
  wrong_code: 'That code is not right, or was already used. Wait for the next code and try again.',
  sign_in_again: 'Signing in took too long. Start again.',
  password_too_short: 'Use at least 12 characters.',
  password_has_username: 'The password must not contain the username.',
  password_too_simple: 'Use more different characters.',
  password_unchanged: 'Choose a password different from the one-time password.',
  passwords_differ: 'The two passwords are not the same.',
  email_code_wait: 'A code was just sent. Wait a minute before asking for another.',
  email_code_expired: 'This code has expired or was tried too many times. Send a new one.',
  email_codes_unavailable: 'Codes by email are not available for this account. Use your authenticator app.',
  authenticator_needed_after_reset: 'Your password was just reset by email: for 24 hours, sign in with your authenticator app (or ask an administrator).',
  required: 'This is required.',
  too_young: 'Customers must be 18 or older (accounts for minors, with a guardian, come later).',
  invalid_national_id: 'A Rwandan national ID has 16 digits.',
  national_id_birth_year: 'Digits 2 to 5 of the national ID should be the year of birth.',
  invalid_document_number: 'Use 5 to 20 letters and digits.',
  invalid_id_type: 'Choose the type of identity document.',
  id_expired: 'This document has expired.',
  invalid_phone: 'Use a Rwandan mobile number (07…) or an international number starting with +.',
  invalid_email: 'This email address does not look right.',
  invalid_country: 'Choose a country.',
  invalid_tin: 'A TIN has 9 digits.',
  pep_details_required: 'Say what makes this person politically exposed (role, since when).',
  owners_required: 'A company needs at least one beneficial owner.',
  owners_only_for_companies: 'Only companies have beneficial owners.',
  ownership_over_100: 'Ownership adds up to more than 100%.',
  invalid_percent: 'Ownership is a percentage above 0 and up to 100.',
  too_many_owners: 'At most 20 owners.',
  branch_required: 'Choose the branch.',
  duplicate_customer: 'A customer with this document or registration number already exists.',
  customer_not_pending: 'This customer is no longer waiting for approval.',
  email_required: 'Give an email address: the link to choose a password goes there.',
  email_domain: 'Use the bank\'s own email address for staff.',
  inactive: 'This account is deactivated.',
  customer_not_active: 'Only an active customer can be changed.',
  type_cannot_change: 'A customer cannot change between individual and company.',
  change_waiting: 'A change to this customer is already waiting for compliance.',
  nothing_changed: 'Nothing was changed.',
  invalid_document_kind: 'Choose what the document is.',
  file_required: 'Choose a file.',
  file_too_large: 'The file is larger than 5 MB.',
  unsupported_file: 'Only PDF, JPEG or PNG files (scans or photos of the documents).',
  authoriser_needed: 'The next working day is after the system date: a second operations officer must approve.',
  too_far_ahead: 'Close of business cannot run that far ahead of the system date (see the calendar settings).',
  processing_date_moved: 'The processing date has moved since this was asked.',
  test_mode_off: 'Moving the date freely is only for test mode.',
  only_forward: 'The processing date only moves forward: a closed day is never reopened.',
  too_many_days: 'At most 400 days at once.',
  invalid_working_days: 'Choose at least one working day.',
  invalid_days_ahead: 'Between 0 and 10 days.',
  invalid_back_value_days: 'Between 0 and 365 days.',
  day_already_set: 'This date is already in the calendar.',
  date_not_after_processing_date: 'Only dates after the processing date can change.',
  no_working_day: 'The calendar has no working day in the coming year.',
  code_taken: 'This code is already used.',
  invalid_code: 'Codes use 2 to 20 capital letters, digits or hyphens.',
  charge_is_zero: 'A charge needs an amount or a percentage.',
  min_above_max: 'The minimum is above the maximum.',
  wrong_gl_type_liability: 'Balances go to a liability GL account (customer deposits).',
  wrong_gl_type_expense: 'Interest goes to an expense GL account.',
  wrong_gl_type_income: 'Charges go to an income GL account.',
  balance_gl_must_be_system_only: 'The balances GL must be "system only": customer money never moves by manual journal.',
  interest_gl_required: 'A product that pays interest needs an interest expense GL account.',
  invalid_rate: 'A rate between 0 and 100%, at most 4 decimals.',
  invalid_capitalise: 'Fixed deposits pay interest at maturity; other products monthly or never.',
  term_required: 'A fixed deposit needs a term (7 to 3,660 days).',
  invalid_dormancy: 'Dormant after 30 to 3,660 days without activity.',
  unknown_charge: 'One of the charges does not exist or is not active.',
  line_cannot_change: 'A product does not change between current, savings and fixed deposit.',
  unknown_product: 'Choose an active product.',
  below_min_opening: 'Below the product\'s minimum opening amount.',
  not_customers_account: 'Choose one of this customer\'s own accounts.',
  account_not_active: 'The account is not active.',
  account_not_pending: 'This account is no longer waiting for approval.',
  account_dormant: 'The account is dormant: reactivate it first (a branch manager approves).',
  account_restricted: 'A posting restriction stops this movement.',
  insufficient_funds: 'Not enough available balance (holds and the minimum balance are kept).',
  same_account: 'Choose two different accounts.',
  not_for_fixed_deposits: 'Fixed deposits are funded when opened and paid out at maturity.',
  unknown_account_number: 'No account has this number.',
  hold_not_active: 'This hold is no longer active.',
  account_not_dormant: 'The account is not dormant.',
  fixed_deposits_close_at_maturity: 'A fixed deposit closes at maturity.',
  account_has_holds: 'Release the holds first.',
  balance_must_be_moved: 'Choose where the balance goes.',
  use_account_reversal: 'This entry moved customers\' money: reverse it from the account (a branch manager approves).',
  not_an_account_movement: 'This journal entry did not move a customer account.',
  gl_missing: 'A GL account the cash desk needs is missing or closed (1010, 1020, 1100, 5400, 4900).',
  staff_has_no_branch: 'Your staff record has no branch: an administrator sets it.',
  not_enough_cash_in_vault: 'Not enough cash in the vault.',
  till_already_open: 'Your till is already open (or waiting to open or close).',
  till_not_opening: 'This till is no longer waiting to open.',
  till_not_closing: 'This till is no longer waiting to close.',
  till_not_open: 'Open your till first (the head teller approves).',
  not_enough_cash_in_till: 'Not enough cash in the till.',
  reset_link_invalid: 'This link has expired or was already used. Ask for a new one.',
  forbidden: 'Your role does not allow this.',
  offline: 'Nezal Corebanking cannot be reached. Check your connection and try again.',
  conflict: 'This conflicts with something already recorded.',
  invalid: 'Some information is missing or not valid.',
  not_found: 'Not found.',
  already_exists: 'This already exists.',
  invalid_username: 'Usernames use 3–40 lowercase letters, digits, dots, hyphens or underscores.',
  unknown_branch: 'Choose an active branch.',
  own_roles: 'Another administrator must change your roles.',
  own_account: 'Another administrator must do this for your account.',
  own_request: 'Someone else must approve your own request.',
  already_decided: 'This was already decided.',
  reason_required: 'Give a reason.',
  narrative_required: 'Describe the entry.',
  two_lines_or_more: 'An entry needs two lines or more.',
  too_many_lines: 'Too many lines.',
  unknown_account: 'There is no account with this code.',
  account_not_postable: 'This is a heading or a closed account: it takes no entries.',
  system_account: 'Only the system posts to this account (customer money goes through customer accounts).',
  debit_or_credit: 'Each line is either a debit or a credit.',
  invalid_amount: 'Amounts are positive, with at most two decimals.',
  not_balanced: 'Debits and credits must be equal.',
  value_date_in_future: 'The value date cannot be after the business date.',
  value_date_too_old: 'The value date is too far before the business date.',
  role_conflict: 'Administrators and internal auditors hold no other role.',
  already_reversed: 'This entry was already reversed.',
  is_a_reversal: 'A reversal is not reversed: post a new entry instead.',
  end_of_day_running: 'End of day is running: try again in a moment.',
  next_day_not_reached: 'The next business day has not started yet.',
  no_open_day: 'No business day is open.',
  parent_is_postable: 'Choose a heading (an account that takes no entries) as the parent.',
  outside_product_limits: 'Outside the loan product\'s limits (amount or term).',
  loan_not_applied: 'This loan is no longer waiting for approval.',
  loan_not_active: 'The loan is not active.',
  more_than_owed: 'More than the loan needs to settle it today.',
  more_than_due: 'More than is due.',
  nothing_to_write_off: 'Nothing is left to write off.',
  every_class_required: 'Give every class, in order.',
  days_must_increase: 'Normal starts at 0 days and each class starts later than the one before.',
  below_minimum: 'Lower than the minimum.',
  unknown_customer: 'No such customer.',
  unknown: 'Something went wrong. Try again.',
};

export function message(code: string | null | undefined): string {
  return (code && MESSAGES[code]) || MESSAGES['unknown'];
}

export const ROLE_NAMES: Record<string, string> = {
  ADMIN: 'Administrator', FINANCE: 'Finance', OPERATIONS: 'Operations', AUDITOR: 'Internal audit', COMPLIANCE: 'Compliance', CUSTOMER_SERVICE: 'Customer service',
  TELLER: 'Teller', HEAD_TELLER: 'Head teller', BRANCH_MANAGER: 'Branch manager', CREDIT_OFFICER: 'Credit officer', CREDIT_MANAGER: 'Credit manager',
};

export const ROLE_DUTIES: Record<string, string> = {
  ADMIN: 'Staff, roles and branches. Cannot move money; holds no other role.',
  FINANCE: 'Chart of accounts, manual journals and their approval, reports.',
  OPERATIONS: 'Runs close of business; keeps the bank calendar (authorised by another officer).',
  AUDITOR: 'Reads everything, including the audit log. Changes nothing; holds no other role.',
  COMPLIANCE: 'Approves new customers and their KYC; AML later.',
  CUSTOMER_SERVICE: 'Opens customers and accounts, makes transfers, places holds.',
  TELLER: 'Takes deposits and pays withdrawals at their till.', HEAD_TELLER: 'Keeps the vault; approves tills and cash above the limit.',
  BRANCH_MANAGER: 'Approves account openings, large transfers, hold releases, closures and reversals.', CREDIT_OFFICER: 'Loan applications and repayments.', CREDIT_MANAGER: 'Approves (and so disburses) loans; asks for write-offs.',
};

/** How the core names a customer's fields, in words. */
export const FIELD_NAMES: Record<string, string> = {
  display_name: 'Name', first_name: 'First name', last_name: 'Last name', other_names: 'Other names', date_of_birth: 'Date of birth',
  gender: 'Sex', nationality: 'Nationality', id_type: 'Document', id_number: 'Document number', id_expiry: 'Document expires',
  occupation: 'Occupation', employer: 'Employer', legal_name: 'Legal name', trading_name: 'Trading name',
  registration_number: 'RDB registration', tin: 'TIN', incorporation_date: 'Incorporated', industry: 'Industry', phone: 'Phone',
  email: 'Email', country: 'Country', province: 'Province', district: 'District', sector: 'Sector', cell: 'Cell', village: 'Village',
  street: 'Street', source_of_funds: 'Source of funds', expected_monthly_turnover: 'Expected monthly turnover (RWF)',
  pep: 'Politically exposed', pep_details: 'Why politically exposed', risk_rating: 'Risk rating', beneficial_owners: 'Beneficial owners',
};

/** 1500000.5 -> "1,500,000.50": amounts stay strings from the core; only the display is grouped. */
export function amount(value: string | null | undefined): string {
  if (value === null || value === undefined || value === '') return '';
  const negative = value.startsWith('-');
  const [whole, cents = ''] = (negative ? value.slice(1) : value).split('.');
  const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  return (negative ? '−' : '') + grouped + '.' + (cents + '00').slice(0, 2);
}

/** Adds decimal strings exactly (in cents), for running totals on screen. */
export function sum(values: (string | null | undefined)[]): string {
  let cents = 0n;
  for (const raw of values) {
    const v = (raw ?? '').replace(/[,\s]/g, '');
    if (!/^\d+(\.\d{1,2})?$/.test(v)) continue;
    const [w, c = ''] = v.split('.');
    cents += BigInt(w) * 100n + BigInt((c + '00').slice(0, 2));
  }
  const s = cents.toString().padStart(3, '0');
  return s.slice(0, -2) + '.' + s.slice(-2);
}
