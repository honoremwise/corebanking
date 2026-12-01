import { HttpClient, HttpErrorResponse, HttpInterceptorFn, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, catchError, throwError } from 'rxjs';

export type Role = string;

export interface AuthState { signed_in: boolean; next: 'change_password' | 'mfa_setup' | 'mfa' | null; email?: string | null }
export interface BusinessDay { date: string; status: 'OPEN' | 'CLOSING' | 'CLOSED' }
export interface Me {
  id: string; username: string; full_name: string; roles: Role[]; permissions: string[];
  branch: { id: string; code: string; name: string } | null;
  bank_name: string; base_currency: string; business_date: BusinessDay; system_time: string; test_mode: boolean;
}
export interface CalendarDay { date: string; kind: 'HOLIDAY' | 'WORKING'; name: string }
export interface CalendarInfo {
  processing_date: string; system_date: string; next_working_day: string; next_needs_authoriser: boolean; next_too_far_ahead: boolean;
  settings: { working_days: number[]; max_days_ahead: number; back_value_days: number }; days: CalendarDay[]; test_mode: boolean;
}
export interface Branch { id: string; code: string; name: string; active: boolean }
export interface StaffMember {
  id: string; username: string; full_name: string; email: string | null; branch_id: string | null; roles: Role[];
  active: boolean; mfa_enabled: boolean; must_change_password: boolean; locked: boolean;
  last_login_at: string | null; created_at: string;
}
export interface GlAccount {
  id: string; code: string; name: string; type: 'ASSET' | 'LIABILITY' | 'EQUITY' | 'INCOME' | 'EXPENSE';
  currency: string; parent_id: string | null; parent_code: string | null; postable: boolean; manual_posting: boolean; active: boolean;
}
export interface JournalRow {
  ref: string; business_date: string; value_date: string; posted_at: string; narrative: string; source: string;
  maker: string; checker: string | null; total: string; reversed: boolean;
}
export interface Page<T> { items: T[]; page: number; more: boolean }
export interface EntryLine { gl_code: string; gl_name: string; currency: string; debit: string; credit: string; narrative: string | null }
export interface Entry {
  id: number; ref: string; business_date: string; value_date: string; posted_at: string; narrative: string; source: string;
  branch_id: string | null; maker: string; checker: string | null; reversal_of: string | null; reversed_by: string | null; lines: EntryLine[];
}
export interface LineInput { gl_code: string; debit: string | null; credit: string | null; narrative: string | null }
export interface Approval {
  id: string; kind: string; summary: string; payload: Record<string, unknown>; status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED';
  maker_id: string; maker_name: string; created_at: string; checker_name: string | null; decided_at: string | null;
  reason: string | null; result_ref: string | null; can_decide: boolean; mine: boolean;
  steps: string[]; level: number; decisions: { level: number; role: string; checker_name: string; decided_at: string }[];
}
export interface ApprovalRoute {
  id: string; kind: string; name: string; priority: number; min_amount: string | null; max_amount: string | null; branch_id: string | null;
  branch_code: string | null; branch_name: string | null; submit_roles: string[]; steps: string[]; active: boolean; created_by: string;
}
export interface TrialLine { code: string; name: string; type: string; currency: string; debit: string; credit: string; balance: string }
export interface TrialBalance { as_of: string; lines: TrialLine[]; totals: { currency: string; debit: string; credit: string; balanced: boolean }[] }
export type Risk = 'LOW' | 'MEDIUM' | 'HIGH';
export type CustomerStatus = 'PENDING' | 'ACTIVE' | 'REJECTED' | 'CLOSED';
export interface CustomerRow {
  id: string; number: string; type: 'INDIVIDUAL' | 'COMPANY'; status: CustomerStatus; display_name: string; id_number: string | null;
  registration_number: string | null; phone: string | null; risk_rating: Risk; pep: boolean; kyc_review_due: string | null;
  branch_code: string; created_at: string;
}
export interface OwnerInput {
  full_name: string; nationality: string; id_type: string; id_number: string; date_of_birth: string | null; ownership_percent: string; pep: boolean;
}
export interface CustomerInput {
  type: 'INDIVIDUAL' | 'COMPANY'; branch_id: string | null;
  first_name: string | null; last_name: string | null; other_names: string | null; date_of_birth: string | null; gender: string | null;
  nationality: string | null; id_type: string | null; id_number: string | null; id_expiry: string | null; occupation: string | null; employer: string | null;
  legal_name: string | null; trading_name: string | null; registration_number: string | null; tin: string | null; incorporation_date: string | null; industry: string | null;
  phone: string | null; email: string | null; country: string; province: string | null; district: string | null; sector: string | null;
  cell: string | null; village: string | null; street: string | null;
  source_of_funds: string; expected_monthly_turnover: string | null; pep: boolean; pep_details: string | null; beneficial_owners: OwnerInput[];
}
/** A customer's full record: every column, plus owners and the onboarding decision. */
export type Customer = Record<string, unknown> & {
  id: string; number: string; type: 'INDIVIDUAL' | 'COMPANY'; status: CustomerStatus; display_name: string; risk_rating: Risk;
  risk_reasons: string[]; pep: boolean; tax_exempt: boolean; branch_code: string; branch_name: string; created_by_name: string; approved_by_name: string | null;
  created_at: string; approved_at: string | null; kyc_review_due: string | null; rejection_reason: string | null;
  beneficial_owners: (OwnerInput & { ownership_percent: string })[];
  approval: { id: string; status: string; checker_name: string | null; decided_at: string | null; reason: string | null } | null;
  pending_change: { id: string; maker_name: string; created_at: string; reason: string; changes: FieldChange[] } | null;
  documents: CustomerDocument[];
};
export interface CustomerDocument {
  id: string; kind: string; description: string | null; file_name: string; content_type: string; size_bytes: number;
  sha256: string; uploaded_by: string; uploaded_at: string;
}
export interface FieldChange { field: string; before: string | null; after: string | null }
export interface Product {
  id: string; code: string; name: string; line: 'CURRENT' | 'SAVINGS' | 'FIXED_DEPOSIT'; currency: string; interest_rate: string;
  capitalise: string; min_balance: string; min_opening: string; dormant_after_days: number | null; term_days: number | null;
  status: 'ACTIVE' | 'RETIRED'; balance_gl_code: string; balance_gl_name: string; interest_gl_code: string | null; accounts: number;
  tier_method: 'NONE' | 'LEVEL' | 'BAND'; tiers: { from_balance: string; rate: string }[];
  charge_codes: string[];
}
export interface Charge {
  id: string; code: string; name: string; kind: 'MONTHLY' | 'TRANSACTION'; event: string | null; flat_amount: string; percent: string;
  min_amount: string | null; max_amount: string | null; active: boolean; income_gl_code: string; income_gl_name: string;
}
export interface AccountRow {
  id: string; number: string; title: string; status: string; balance: string; restriction: string; currency: string; maturity_date: string | null;
  product_code: string; product_name: string; line: string; customer_number: string; customer_id: string; customer_name: string;
}
export interface Hold { id: string; amount: string; reason: string; until_date: string | null; status: string; created_at: string; placed_by: string }
export interface Account extends AccountRow {
  accrued_interest: string; interest_rate: string; restriction_reason: string | null; opened_on: string | null; closed_on: string | null;
  last_activity_on: string | null; principal: string | null; maturity_instruction: string | null; payout_account: string | null;
  funding_account: string | null; min_balance: string; branch_code: string; available: string; holds: Hold[];
  overdraft_limit: string; overdraft_rate: string | null; overdraft_expiry: string | null; excess_since: string | null; accrued_debit_interest: string;
}
export interface StatementLine {
  business_date: string; value_date: string; code: string; code_name: string; narrative: string; debit: string; credit: string; balance_after: string; ref: string;
}
export interface Statement extends Account { from: string; to: string; opening_balance: string; closing_balance: string; entries: StatementLine[] }
export interface Desk {
  till: { id: string; status: string; balance: string; opened_on: string | null; counted: string | null } | null;
  movements: { kind: string; amount: string; currency: string; created_at: string; ref: string; narrative: string }[];
  vault: string | null; tills: { id: string; status: string; balance: string; opened_on: string | null; teller: string }[];
  till_foreign: { currency: string; balance: string }[]; vault_foreign: { currency: string; balance: string }[];
}
export interface AuditLine { id: number; at: string; username: string | null; action: string; entity: string | null; entity_id: string | null; details: Record<string, unknown>; ip: string | null }

/** The code and field of a refusal from the core, e.g. { code: 'not_balanced', field: 'lines' }. */
export function problem(err: unknown): { code: string; field: string | null } {
  if (err instanceof HttpErrorResponse) {
    const body = err.error as { code?: string; field?: string | null } | null;
    if (body && typeof body.code === 'string') return { code: body.code, field: body.field ?? null };
    if (err.status === 0) return { code: 'offline', field: null };
    if (err.status === 403) return { code: 'forbidden', field: null };
  }
  return { code: 'unknown', field: null };
}

function params(values: Record<string, string | number | null | undefined>): HttpParams {
  let p = new HttpParams();
  for (const [k, v] of Object.entries(values)) if (v !== null && v !== undefined && v !== '') p = p.set(k, String(v));
  return p;
}

@Injectable({ providedIn: 'root' })
export class Api {
  private http = inject(HttpClient);

  // Signing in
  authState(): Observable<AuthState> { return this.http.get<AuthState>('/api/auth/state'); }
  login(username: string, password: string): Observable<AuthState> { return this.http.post<AuthState>('/api/auth/login', { username, password }); }
  changePassword(newPassword: string): Observable<AuthState> { return this.http.post<AuthState>('/api/auth/password', { new_password: newPassword }); }
  mfaSetup(): Observable<{ secret: string; uri: string }> { return this.http.get<{ secret: string; uri: string }>('/api/auth/mfa/setup'); }
  mfa(code: string, via: 'app' | 'email' = 'app'): Observable<AuthState> { return this.http.post<AuthState>('/api/auth/mfa', { code, via }); }
  mfaEmail(): Observable<{ sent: boolean; email: string }> { return this.http.post<{ sent: boolean; email: string }>('/api/auth/mfa/email', {}); }
  forgot(username: string): Observable<{ sent: boolean }> { return this.http.post<{ sent: boolean }>('/api/auth/forgot', { username }); }
  resetWithLink(token: string, newPassword: string): Observable<{ done: boolean }> { return this.http.post<{ done: boolean }>('/api/auth/reset', { token, new_password: newPassword }); }
  logout(): Observable<AuthState> { return this.http.post<AuthState>('/api/auth/logout', {}); }
  me(): Observable<Me> { return this.http.get<Me>('/api/me'); }

  // Business date
  closeDay(): Observable<{ date?: string; status?: string; approval_id?: string; next?: string }> {
    return this.http.post<{ date?: string; status?: string; approval_id?: string; next?: string }>('/api/business-date/close', {});
  }
  moveDate(to: string): Observable<BusinessDay> { return this.http.post<BusinessDay>('/api/business-date/move', { to }); }
  calendar(): Observable<CalendarInfo> { return this.http.get<CalendarInfo>('/api/calendar'); }
  calendarSettings(s: { working_days: number[]; max_days_ahead: number; back_value_days: number }): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>('/api/calendar/settings', s);
  }
  addCalendarDay(d: { date: string; kind: string; name: string }): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>('/api/calendar/days', d);
  }
  removeCalendarDay(date: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/calendar/days/${date}/remove`, {});
  }

  // Staff and branches
  branches(): Observable<Branch[]> { return this.http.get<Branch[]>('/api/branches'); }
  saveBranch(b: { code: string; name: string; active: boolean }, id?: string): Observable<Branch> {
    return id ? this.http.put<Branch>(`/api/branches/${id}`, b) : this.http.post<Branch>('/api/branches', b);
  }
  staff(): Observable<StaffMember[]> { return this.http.get<StaffMember[]>('/api/staff'); }
  createStaff(s: { username: string; full_name: string; email: string; branch_id: string | null; roles: Role[] }): Observable<StaffMember> {
    return this.http.post<StaffMember>('/api/staff', s);
  }
  updateStaff(id: string, s: { full_name: string; email: string | null; branch_id: string | null; roles: Role[] }): Observable<StaffMember> {
    return this.http.put<StaffMember>(`/api/staff/${id}`, s);
  }
  staffAction(id: string, action: 'deactivate' | 'activate' | 'unlock' | 'reset-mfa'): Observable<StaffMember> {
    return this.http.post<StaffMember>(`/api/staff/${id}/${action}`, {});
  }
  sendPasswordLink(id: string): Observable<StaffMember> { return this.http.post<StaffMember>(`/api/staff/${id}/send-password-link`, {}); }

  // Ledger
  glAccounts(): Observable<GlAccount[]> { return this.http.get<GlAccount[]>('/api/gl-accounts'); }
  createGlAccount(a: { code: string; name: string; parent_code: string; postable: boolean; manual_posting: boolean }): Observable<GlAccount> {
    return this.http.post<GlAccount>('/api/gl-accounts', a);
  }
  updateGlAccount(id: string, a: { name: string; active: boolean; manual_posting: boolean }): Observable<GlAccount> {
    return this.http.put<GlAccount>(`/api/gl-accounts/${id}`, a);
  }
  journal(f: { from?: string; to?: string; q?: string; page?: number }): Observable<Page<JournalRow>> {
    return this.http.get<Page<JournalRow>>('/api/journal', { params: params(f) });
  }
  entry(ref: string): Observable<Entry> { return this.http.get<Entry>(`/api/journal/${encodeURIComponent(ref)}`); }
  requestJournal(j: { narrative: string; value_date: string | null; lines: LineInput[] }): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>('/api/journal/requests', j);
  }
  requestReversal(ref: string, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/journal/${encodeURIComponent(ref)}/reverse`, { reason });
  }
  trialBalance(date?: string): Observable<TrialBalance> { return this.http.get<TrialBalance>('/api/reports/trial-balance', { params: params({ date }) }); }

  // Customers
  customers(f: { q?: string; status?: string; page?: number }): Observable<Page<CustomerRow>> {
    return this.http.get<Page<CustomerRow>>('/api/customers', { params: params(f) });
  }
  customer(id: string): Observable<Customer> { return this.http.get<Customer>(`/api/customers/${id}`); }
  changeCustomer(id: string, reason: string, customer: CustomerInput): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/customers/${id}/changes`, { reason, customer });
  }
  addDocument(id: string, kind: string, description: string, file: File): Observable<CustomerDocument> {
    const form = new FormData();
    form.append('kind', kind);
    if (description.trim()) form.append('description', description.trim());
    form.append('file', file, file.name);
    return this.http.post<CustomerDocument>(`/api/customers/${id}/documents`, form);
  }
  openCustomer(c: CustomerInput): Observable<{ id: string; number: string; status: string; risk_rating: Risk; approval_id: string }> {
    return this.http.post<{ id: string; number: string; status: string; risk_rating: Risk; approval_id: string }>('/api/customers', c);
  }

  // Products, charges, accounts
  products(): Observable<Product[]> { return this.http.get<Product[]>('/api/products'); }
  charges(): Observable<Charge[]> { return this.http.get<Charge[]>('/api/charges'); }
  saveProduct(p: Record<string, unknown>, id?: string): Observable<{ approval_id: string }> {
    return id ? this.http.put<{ approval_id: string }>(`/api/products/${id}`, p) : this.http.post<{ approval_id: string }>('/api/products', p);
  }
  saveCharge(c: Record<string, unknown>, id?: string): Observable<{ approval_id: string }> {
    return id ? this.http.put<{ approval_id: string }>(`/api/charges/${id}`, c) : this.http.post<{ approval_id: string }>('/api/charges', c);
  }
  accounts(f: { customer?: string; q?: string }): Observable<AccountRow[]> { return this.http.get<AccountRow[]>('/api/accounts', { params: params(f) }); }
  account(id: string): Observable<Account> { return this.http.get<Account>(`/api/accounts/${id}`); }
  statement(id: string, from?: string, to?: string): Observable<Statement> {
    return this.http.get<Statement>(`/api/accounts/${id}/statement`, { params: params({ from, to }) });
  }
  openAccount(a: Record<string, unknown>): Observable<{ id: string; number: string; approval_id: string }> {
    return this.http.post<{ id: string; number: string; approval_id: string }>('/api/accounts', a);
  }
  transfer(t: Record<string, unknown>): Observable<{ ref?: string; approval_id?: string }> {
    return this.http.post<{ ref?: string; approval_id?: string }>('/api/transfers', t);
  }
  accountAction(id: string, action: 'holds' | 'restriction' | 'reactivate' | 'close', body: Record<string, unknown>): Observable<{ id?: string; approval_id?: string }> {
    return this.http.post<{ id?: string; approval_id?: string }>(`/api/accounts/${id}/${action}`, body);
  }
  releaseHold(id: string): Observable<{ approval_id: string }> { return this.http.post<{ approval_id: string }>(`/api/holds/${id}/release`, {}); }
  reverseEntry(ref: string, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/account-entries/${encodeURIComponent(ref)}/reverse`, { reason });
  }

  // Roles and permissions
  roles(): Observable<RoleDef[]> { return this.http.get<RoleDef[]>('/api/roles'); }
  approvalRoutes(): Observable<ApprovalRoute[]> { return this.http.get<ApprovalRoute[]>('/api/approval-routes'); }
  approvalRouteKinds(): Observable<string[]> { return this.http.get<string[]>('/api/approval-routes/kinds'); }
  saveApprovalRoute(r: Record<string, unknown>): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>('/api/approval-routes', r);
  }
  permissions(): Observable<PermissionDef[]> { return this.http.get<PermissionDef[]>('/api/permissions'); }
  newRole(r: RoleIn): Observable<{ approval_id: string }> { return this.http.post<{ approval_id: string }>('/api/roles', r); }
  changeRole(code: string, r: RoleIn): Observable<{ approval_id: string }> { return this.http.put<{ approval_id: string }>(`/api/roles/${code}`, r); }

  // Loans
  loanProducts(): Observable<LoanProduct[]> { return this.http.get<LoanProduct[]>('/api/loan-products'); }
  newLoanProduct(p: Record<string, unknown>): Observable<{ approval_id: string }> { return this.http.post<{ approval_id: string }>('/api/loan-products', p); }
  changeLoanProduct(code: string, p: Record<string, unknown>): Observable<{ approval_id: string }> {
    return this.http.put<{ approval_id: string }>(`/api/loan-products/${code}`, p);
  }
  loanGlRoles(): Observable<{ key: string; label: string; default: string; type: string }[]> {
    return this.http.get<{ key: string; label: string; default: string; type: string }[]>('/api/loan-products/gl-roles');
  }
  loanClasses(): Observable<LoanClass[]> { return this.http.get<LoanClass[]>('/api/loan-classes'); }
  saveLoanClasses(c: LoanClass[]): Observable<{ approval_id: string }> { return this.http.put<{ approval_id: string }>('/api/loan-classes', c); }
  loans(f: { customer?: string; status?: string; q?: string }): Observable<LoanRow[]> { return this.http.get<LoanRow[]>('/api/loans', { params: params(f) }); }
  loan(id: string): Observable<Loan> { return this.http.get<Loan>(`/api/loans/${id}`); }
  portfolio(): Observable<Portfolio> { return this.http.get<Portfolio>('/api/loans/portfolio'); }
  previewLoan(p: Record<string, unknown>): Observable<LoanPreview> { return this.http.post<LoanPreview>('/api/loans/preview', p); }
  applyLoan(p: Record<string, unknown>): Observable<{ id: string; number: string; approval_id: string }> {
    return this.http.post<{ id: string; number: string; approval_id: string }>('/api/loans', p);
  }
  repayLoan(id: string, amount: string): Observable<{ ref: string }> { return this.http.post<{ ref: string }>(`/api/loans/${id}/repayments`, { amount }); }
  addCollateral(id: string, c: Record<string, unknown>): Observable<{ id: string }> {
    return this.http.post<{ id: string }>(`/api/loans/${id}/collateral`, c);
  }
  releaseCollateral(id: string, item: string, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/loans/${id}/collateral/${item}/release`, { reason });
  }
  restructureLoan(id: string, r: Record<string, unknown>): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/loans/${id}/restructure`, r);
  }
  watchlist(q = ''): Observable<WatchEntry[]> {
    return this.http.get<WatchEntry[]>('/api/watchlist', { params: q ? { q } : {} });
  }
  watchlistMatches(): Observable<WatchMatch[]> {
    return this.http.get<WatchMatch[]>('/api/watchlist/matches');
  }
  addToWatchlist(e: Record<string, unknown>): Observable<{ id: string; matches: number }> {
    return this.http.post<{ id: string; matches: number }>('/api/watchlist', e);
  }
  importWatchlist(e: Record<string, unknown>): Observable<{ added: number; matches: number }> {
    return this.http.post<{ added: number; matches: number }>('/api/watchlist/import', e);
  }
  removeFromWatchlist(id: string, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/watchlist/${id}/remove`, { reason });
  }
  screenWatchlist(): Observable<{ matches: number }> {
    return this.http.post<{ matches: number }>('/api/watchlist/screen', {});
  }
  writeOffLoan(id: string, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/loans/${id}/write-off`, { reason });
  }

  // Currencies
  currencies(): Observable<Currency[]> { return this.http.get<Currency[]>('/api/currencies'); }
  rateHistory(code: string): Observable<RateRow[]> { return this.http.get<RateRow[]>(`/api/currencies/${code}/rates`); }
  newRates(r: { effective_on: string | null; rates: { currency: string; buy: string; mid: string; sell: string }[] }): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>('/api/exchange-rates', r);
  }
  fxQuote(from: string, to: string, amount: string): Observable<FxQuote> {
    return this.http.get<FxQuote>('/api/fx/quote', { params: params({ from, to, amount }) });
  }
  exchange(e: Record<string, unknown>): Observable<{ ref?: string; approval_id?: string; credited?: string; rate?: string }> {
    return this.http.post<{ ref?: string; approval_id?: string; credited?: string; rate?: string }>('/api/fx/exchange', e);
  }

  // Cheques
  cheques(account: string): Observable<ChequeInfo> { return this.http.get<ChequeInfo>(`/api/accounts/${account}/cheques`); }
  issueChequeBook(account: string, leaves: number): Observable<{ first_number: number; last_number: number }> {
    return this.http.post<{ first_number: number; last_number: number }>(`/api/accounts/${account}/cheque-books`, { leaves });
  }
  stopCheques(account: string, from: number, to: number | null, reason: string): Observable<{ stopped: number }> {
    return this.http.post<{ stopped: number }>(`/api/accounts/${account}/cheques/stop`, { from_number: from, to_number: to, reason });
  }
  liftStop(account: string, number: number, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/accounts/${account}/cheques/lift`, { number, reason });
  }
  presentCheque(c: Record<string, unknown>): Observable<{ ref?: string; approval_id?: string; returned?: boolean; reason?: string }> {
    return this.http.post<{ ref?: string; approval_id?: string; returned?: boolean; reason?: string }>('/api/cheques/present', c);
  }
  returnedCheques(): Observable<Record<string, unknown>[]> { return this.http.get<Record<string, unknown>[]>('/api/cheques/returned'); }

  // AML and KYC
  amlAlerts(status?: string): Observable<AmlAlert[]> { return this.http.get<AmlAlert[]>('/api/aml/alerts', { params: params({ status }) }); }
  decideAlert(id: string, d: Record<string, unknown>): Observable<unknown> { return this.http.post(`/api/aml/alerts/${id}/decide`, d); }
  amlRules(): Observable<AmlRule[]> { return this.http.get<AmlRule[]>('/api/aml/rules'); }
  saveAmlRules(r: { code: string; threshold: string; enabled: boolean }[]): Observable<{ approval_id: string }> {
    return this.http.put<{ approval_id: string }>('/api/aml/rules', r);
  }
  amlCashReport<T>(from?: string, to?: string): Observable<T> { return this.http.get<T>('/api/aml/cash-report', { params: params({ from, to }) }); }
  kycQueue(): Observable<KycDue[]> { return this.http.get<KycDue[]>('/api/kyc/reviews'); }
  kycReview(customer: string, note: string): Observable<{ next_due: string }> {
    return this.http.post<{ next_due: string }>(`/api/customers/${customer}/kyc-review`, { note });
  }

  // Standing orders
  standingOrders(account?: string): Observable<StandingOrder[]> { return this.http.get<StandingOrder[]>('/api/standing-orders', { params: params({ account }) }); }
  newStandingOrder(o: Record<string, unknown>): Observable<{ id: string; approval_id: string }> {
    return this.http.post<{ id: string; approval_id: string }>('/api/standing-orders', o);
  }
  cancelStandingOrder(id: string): Observable<unknown> { return this.http.post(`/api/standing-orders/${id}/cancel`, {}); }
  taxExemption(customer: string, exempt: boolean, reason: string): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/customers/${customer}/tax-exemption`, { exempt, reason });
  }
  productRates(id: string): Observable<{ effective_on: string; rate: string; tier_method: string; tiers: string; created_at: string }[]> {
    return this.http.get<{ effective_on: string; rate: string; tier_method: string; tiers: string; created_at: string }[]>(`/api/products/${id}/rates`);
  }

  // Overdrafts and limits
  overdrafts(): Observable<OverdraftRow[]> { return this.http.get<OverdraftRow[]>('/api/overdrafts'); }
  requestOverdraft(account: string, body: Record<string, unknown>): Observable<{ approval_id: string }> {
    return this.http.post<{ approval_id: string }>(`/api/accounts/${account}/overdraft`, body);
  }
  bankLimits(): Observable<BankLimits> { return this.http.get<BankLimits>('/api/bank-limits'); }
  saveBankLimits(l: BankLimits): Observable<{ approval_id: string }> { return this.http.put<{ approval_id: string }>('/api/bank-limits', l); }
  exposure(customer: string): Observable<{ exposure: string; single_obligor_limit: string }> {
    return this.http.get<{ exposure: string; single_obligor_limit: string }>(`/api/customers/${customer}/exposure`);
  }

  // Teller and reports
  desk(): Observable<Desk> { return this.http.get<Desk>('/api/teller'); }
  teller(action: 'till/open' | 'till/close' | 'deposit' | 'withdrawal' | 'vault', body: Record<string, unknown>): Observable<{ ref?: string; approval_id?: string }> {
    return this.http.post<{ ref?: string; approval_id?: string }>(`/api/teller/${action}`, body);
  }
  report<T>(name: string, p: Record<string, string | undefined> = {}): Observable<T> {
    return this.http.get<T>(`/api/reports/${name}`, { params: params(p) });
  }

  // Approvals and audit
  approvals(status?: string): Observable<Approval[]> { return this.http.get<Approval[]>('/api/approvals', { params: params({ status }) }); }
  approve(id: string): Observable<Approval> { return this.http.post<Approval>(`/api/approvals/${id}/approve`, {}); }
  reject(id: string, reason: string | null): Observable<Approval> { return this.http.post<Approval>(`/api/approvals/${id}/reject`, { reason }); }
  audit(f: { username?: string; entity?: string; entity_id?: string; page?: number }): Observable<Page<AuditLine>> {
    return this.http.get<Page<AuditLine>>('/api/audit', { params: params(f) });
  }
}

export interface RoleDef { code: string; name: string; description: string | null; built_in: boolean; active: boolean; staff: number; permissions: string[] }
export interface PermissionDef { code: string; group: string; label: string; kind: 'VIEW' | 'ACT' | 'APPROVE' | 'ADMIN' }
export interface RoleIn { code?: string; name: string; description: string | null; permissions: string[]; active: boolean }
export interface LoanProduct {
  id: string; code: string; name: string; method: 'ANNUITY' | 'DECLINING' | 'FLAT'; interest_rate: string; min_amount: string; max_amount: string;
  min_term: number; max_term: number; grace_months: number; fee_percent: string; status: string;
  gls: Record<string, string | null>; classes: LoanClass[]; loans: number;
}
export interface LoanClass { code: string; name?: string; min_days_past_due: number; provision_percent: string }
export interface LoanRow {
  id: string; number: string; status: 'APPLIED' | 'ACTIVE' | 'CLOSED' | 'REJECTED' | 'WRITTEN_OFF'; principal: string; outstanding: string;
  interest_rate: string; term_months: number; disbursed_on: string | null; maturity_date: string | null; days_past_due: number; class: string;
  provision: string; customer: string; customer_number: string; product: string;
}
export interface Instalment {
  n: number; due_date: string; principal: string; interest: string; paid_principal: string; paid_interest: string; interest_recognised: boolean;
}
export interface Loan extends LoanRow {
  customer_id: string; account_id: string; account_number: string; product_name: string; class_name: string; method: string; grace_months: number;
  fee: string; deferred_fee: string; purpose: string; closed_on: string | null; due_now: string; payoff: string; suspended: string; schedule: Instalment[];
  restructured: boolean; restructured_on: string | null; restructure_count: number;
  collateral: CollateralItem[]; collateral_value: string; cover_percent: string | null;
  events: { kind: string; amount: string; note: string | null; created_at: string; ref: string; business_date: string }[];
}
export interface CollateralItem {
  id: string; kind: string; description: string; value: string; valued_on: string | null; reference: string | null; status: string;
  guarantor_customer: string | null; guarantor_number: string | null; guarantor_name: string | null; account_number: string | null;
}
export interface WatchEntry {
  id: string; name: string; aliases: string | null; kind: string; source: string; reference: string | null; active: boolean; created_at: string; hits: number;
}
export interface WatchMatch {
  first_seen: string; customer_id: string; customer_number: string; customer: string; customer_status: string; entry: string; kind: string;
  source: string; reference: string | null; alert: string | null; alert_status: string | null;
}
export interface Portfolio {
  classes: (LoanClass & { loans: number; outstanding: string; provision: string })[];
  outstanding: string; provision: string; non_performing: string; npl_ratio: string;
}
export interface LoanPreview { fee: string; total_interest: string; schedule: { n: number; due_date: string; principal: string; interest: string; total: string }[] }

export interface OverdraftRow {
  id: string; number: string; balance: string; overdraft_limit: string; overdraft_rate: string | null; overdraft_expiry: string | null;
  excess_since: string | null; accrued_debit_interest: string; drawn: string; excess: string; customer: string; customer_number: string; customer_id: string;
}
export interface Currency { code: string; name: string; active: boolean; buy: string | null; mid: string | null; sell: string | null; effective_on: string | null }
export interface RateRow { effective_on: string; buy: string; mid: string; sell: string; entered_by: string; approved_by: string; created_at: string }
export interface FxQuote { from_currency: string; to_currency: string; amount: string; credited: string; rate: string }
export interface ChequeInfo {
  books: { id: string; first_number: number; last_number: number; issued_on: string; unused: number }[];
  cheques: { number: number; status: string; amount: string | null; presented_on: string | null; reason: string | null; payee_account: string | null; ref: string | null }[];
}
export interface AmlAlert {
  id: string; number: string; rule: string; rule_name: string; business_date: string; amount: string; details: string; status: string;
  outcome_note: string | null; str_reference: string | null; decided_at: string | null; decided_by: string | null; customer_id: string;
  customer_number: string; customer: string; risk_rating: string; pep: boolean; account_id: string | null; account_number: string | null;
}
export interface AmlRule { code: string; name: string; description: string; threshold: string; enabled: boolean }
export interface KycDue {
  id: string; number: string; display_name: string; type: string; risk_rating: string; pep: boolean; kyc_review_due: string;
  last_kyc_review: string | null; branch_code: string; overdue: boolean; open_alerts: number;
}
export interface StandingOrder {
  id: string; amount: string; frequency: string; start_date: string; end_date: string | null; next_date: string; narrative: string;
  status: string; failed_since: string | null; runs: number; from_id: string; from_number: string; to_id: string; to_number: string;
  customer: string; beneficiary: string; last_outcome: string | null;
}
export interface BankLimits { transfer_authorise_above: string; cash_authorise_above: string; single_obligor_limit: string; withholding_tax_percent: string }

/** A session that ended (time-out, deactivated, roles changed): back to signing in. */
export const signedOutInterceptor: HttpInterceptorFn = (req, next) =>
  next(req).pipe(
    catchError((err: unknown) => {
      if (err instanceof HttpErrorResponse && err.status === 401 && !req.url.startsWith('/api/auth/')
          && !location.pathname.startsWith('/sign-in')) {
        location.assign('/sign-in');
      }
      return throwError(() => err);
    }),
  );
