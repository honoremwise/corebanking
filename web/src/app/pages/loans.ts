import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { Observable, forkJoin, map, of, switchMap } from 'rxjs';
import { Api, AccountRow, CustomerRow, GlAccount, Loan, LoanClass, LoanPreview, LoanProduct, LoanRow, Portfolio, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

const STATUS: Record<string, string> = { APPLIED: 'Waiting for approval', ACTIVE: 'Active', CLOSED: 'Repaid', REJECTED: 'Rejected', WRITTEN_OFF: 'Written off' };
const METHODS: Record<string, string> = { ANNUITY: 'Equal instalments (annuity)', DECLINING: 'Equal principal, declining interest', FLAT: 'Flat interest' };
const EVENTS: Record<string, string> = { DISBURSEMENT: 'Disbursed', FEE: 'Arrangement fee taken', FEE_EARNED: 'Fee earned', INTEREST_DUE: 'Interest due', SUSPENDED: 'Interest to suspense (non-performing)',
  SUSPENSE_RELEASED: 'Suspended interest paid, earned',
  REPAYMENT: 'Repayment', PROVISION: 'Provision', WRITE_OFF: 'Written off' };

export const SECTORS: Record<string, string> = { AGRICULTURE: 'Agriculture', MINING: 'Mining and quarrying', MANUFACTURING: 'Manufacturing',
  ENERGY_WATER: 'Energy and water', CONSTRUCTION: 'Construction', TRADE: 'Trade (commerce)', HOTELS: 'Hotels and restaurants', TRANSPORT: 'Transport and communication',
  FINANCIAL: 'Financial services', REAL_ESTATE: 'Real estate', PUBLIC: 'Public administration', PERSONAL: 'Personal and household', OTHER: 'Other' };

function errorText(e: unknown): string {
  const p = problem(e);
  const m = message(p.code);
  return p.field && m === message('unknown') ? `Check “${p.field.replace(/_/g, ' ')}” (${p.code.replace(/_/g, ' ')}).` : m;
}

const clean = (v: string | number | null | undefined) => String(v ?? '').replace(/[,\s]/g, '');

/** The loan book: portfolio by class, the loans, new applications, and (finance) loan products and classes. */
@Component({
  selector: 'cb-loans',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head"><div><h1>Loans</h1><p class="muted">A credit officer applies; a credit manager's approval disburses into the customer's account.
      Close of business collects instalments, counts days past due and keeps the provisions.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }

    @if (book(); as b) {
      <section class="sheet">
        <h2>Portfolio</h2>
        <dl class="facts"><dt>Outstanding</dt><dd><b>{{ fmt(b.outstanding) }} RWF</b></dd><dt>Provisions</dt><dd>{{ fmt(b.provision) }} RWF</dd>
          <dt>Non-performing (91+ days)</dt><dd>{{ fmt(b.non_performing) }} RWF · {{ b.npl_ratio }}%</dd></dl>
        <div class="table-wrap"><table>
          <thead><tr><th>Class</th><th>From</th><th class="num">Provision</th><th class="num">Loans</th><th class="num">Outstanding</th><th class="num">Provided</th></tr></thead>
          <tbody>@for (k of b.classes; track k.code) {
            <tr><td>{{ k.name }}</td><td>{{ k.min_days_past_due }} days</td><td class="num">{{ k.provision_percent }}%</td><td class="num">{{ k.loans }}</td>
              <td class="num">{{ fmt(k.outstanding) }}</td><td class="num">{{ fmt(k.provision) }}</td></tr>
          }</tbody></table></div>
      </section>
    }

    @if (session.can('loan.apply')) {
      <section class="sheet">
        <h2>New application</h2>
        <form class="grid" (ngSubmit)="apply()">
          <label>Customer (name or number)<input name="cq" [(ngModel)]="customerQuery" (change)="findCustomers()" placeholder="Search, then choose"></label>
          <label>Choose<select name="cust" [(ngModel)]="customerId" (change)="loadAccounts()" required>
            <option value="">—</option>@for (c of customers(); track c.id) { <option [value]="c.id">{{ c.display_name }} ({{ c.number }})</option> }</select></label>
          <label>Repaid from account<select name="acct" [(ngModel)]="accountId" required>
            <option value="">—</option>@for (a of accounts(); track a.id) { <option [value]="a.id">{{ a.number }} · {{ a.product_name }}</option> }</select></label>
          <label>Product<select name="prod" [(ngModel)]="productCode" required>
            <option value="">—</option>@for (p of activeProducts(); track p.id) { <option [value]="p.code">{{ p.code }} · {{ p.name }} · {{ p.interest_rate }}%</option> }</select></label>
          <label>Amount (RWF)<input name="amt" class="num" [(ngModel)]="amt" inputmode="decimal" required></label>
          <label>Term (months)<input name="term" class="num" [(ngModel)]="term" inputmode="numeric" required></label>
          <label>Economic sector<select name="sector" [(ngModel)]="sector">@for (x of sectors; track x[0]) { <option [value]="x[0]">{{ x[1] }}</option> }</select></label>
          <label class="wide-2">Purpose<input name="purpose" [(ngModel)]="purpose" maxlength="200" required></label>
          <div class="wide actions">
            <button class="btn ghost" type="button" (click)="preview()" [disabled]="busy() || !productCode">Show the schedule</button>
            <button class="btn" type="submit" [disabled]="busy()">Apply</button>
          </div>
        </form>
        @if (schedule(); as s) {
          <p class="small" style="margin-top:12px">Fee {{ fmt(s.fee) }} RWF (taken at disbursement) · interest over the term {{ fmt(s.total_interest) }} RWF</p>
          <div class="table-wrap"><table>
            <thead><tr><th>#</th><th>Due</th><th class="num">Principal</th><th class="num">Interest</th><th class="num">Instalment</th></tr></thead>
            <tbody>@for (i of s.schedule; track i.n) {
              <tr><td>{{ i.n }}</td><td class="nowrap">{{ i.due_date }}</td><td class="num">{{ fmt(i.principal) }}</td><td class="num">{{ fmt(i.interest) }}</td><td class="num">{{ fmt(i.total) }}</td></tr>
            }</tbody></table></div>
        }
      </section>
    }

    <form class="row" (ngSubmit)="load()" style="margin:16px 0 8px">
      <label>Search<input name="q" [(ngModel)]="q" placeholder="Customer or loan number"></label>
      <label>Status<select name="st" [(ngModel)]="status">
        <option value="">All</option>@for (s of statuses; track s[0]) { <option [value]="s[0]">{{ s[1] }}</option> }</select></label>
      <button class="btn ghost" type="submit" style="align-self:flex-end">Find</button>
    </form>
    <div class="table-wrap"><table>
      <thead><tr><th>Loan</th><th>Customer</th><th>Product</th><th>Status</th><th>Class</th><th class="num">Days past due</th><th class="num">Principal</th><th class="num">Outstanding</th></tr></thead>
      <tbody>@for (l of rows(); track l.id) {
        <tr><td class="ref"><a [routerLink]="['/loans', l.id]">{{ l.number }}</a></td><td>{{ l.customer }} <span class="muted small">{{ l.customer_number }}</span></td>
          <td>{{ l.product }}</td><td>{{ statusName(l.status) }}</td><td>{{ l.status === 'ACTIVE' ? l.class : '' }}</td>
          <td class="num">{{ l.status === 'ACTIVE' ? l.days_past_due : '' }}</td><td class="num">{{ fmt(l.principal) }}</td><td class="num">{{ fmt(l.outstanding) }}</td></tr>
      } @empty { <tr><td colspan="8" class="muted">No loans.</td></tr> }</tbody>
    </table></div>

    <section class="sheet" style="margin-top:16px">
      <h2>Loan products</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>Code</th><th>Name</th><th>Method</th><th class="num">Rate</th><th class="num">Amount</th><th class="num">Term</th><th class="num">Grace</th><th class="num">Fee</th><th>Set-up</th><th></th></tr></thead>
        <tbody>@for (p of products(); track p.id) {
          <tr><td class="ref">{{ p.code }}</td><td>{{ p.name }}</td><td class="small">{{ method(p.method) }}</td><td class="num">{{ p.interest_rate }}%</td>
            <td class="num small">{{ fmt(p.min_amount) }} – {{ fmt(p.max_amount) }}</td><td class="num">{{ p.min_term }}–{{ p.max_term }} m</td>
            <td class="num">{{ p.grace_months }} m</td><td class="num">{{ p.fee_percent }}%</td>
            <td class="small">{{ ownGls(p) }} own GLs · {{ p.classes.length ? 'own classes' : 'bank classes' }}@if (p.status === 'RETIRED') { · <span class="tag bad">retired</span> }</td>
            <td>@if (session.can('loan.product.manage')) { <button class="btn ghost small" type="button" (click)="edit(p)">Change</button> }</td></tr>
        } @empty { <tr><td colspan="10" class="muted">No loan products yet.</td></tr> }</tbody></table></div>
      @if (session.can('loan.product.manage')) {
        <h2 style="margin-top:16px">{{ changing ? 'Change loan product ' + np['code'] : 'New loan product' }}</h2>
        <form class="grid" (ngSubmit)="newProduct()">
          <label>Code<input name="pcode" [(ngModel)]="np.code" maxlength="20" required [disabled]="changing"></label>
          <label class="wide-2">Name<input name="pname" [(ngModel)]="np.name" maxlength="120" required></label>
          <label>Method<select name="pmethod" [(ngModel)]="np.method">@for (m of methods; track m[0]) { <option [value]="m[0]">{{ m[1] }}</option> }</select></label>
          <label>Interest rate (% a year)<input name="prate" class="num" [(ngModel)]="np.interest_rate" required></label>
          <label>Arrangement fee (%)<input name="pfee" class="num" [(ngModel)]="np.fee_percent"></label>
          <label>Minimum amount<input name="pmin" class="num" [(ngModel)]="np.min_amount" required></label>
          <label>Maximum amount<input name="pmax" class="num" [(ngModel)]="np.max_amount" required></label>
          <label>Shortest term (months)<input name="pmint" class="num" [(ngModel)]="np.min_term" required></label>
          <label>Longest term (months)<input name="pmaxt" class="num" [(ngModel)]="np.max_term" required></label>
          <label>Grace (months, interest only)<input name="pgrace" class="num" [(ngModel)]="np.grace_months"></label>
          @if (changing) { <label>Status<select name="pstat" [(ngModel)]="np.status"><option value="ACTIVE">Active</option><option value="RETIRED">Retired (no new loans)</option></select></label> }
          <h3 class="wide" style="margin:8px 0 0">GLs <span class="muted small">(empty: the bank's lending GL; fixed once the product has loans)</span></h3>
          @for (r of glRoles(); track r.key) {
            <label>{{ r.label }}<select [name]="'gl-' + r.key" [(ngModel)]="glPick[r.key]">
              <option value="">Bank's ({{ r.default }})</option>
              @for (g of glsOfType(r.type); track g.id) { <option [value]="g.code">{{ g.code }} · {{ g.name }}</option> }</select></label>
          }
          <label class="check wide"><input type="checkbox" name="ownc" [(ngModel)]="ownClasses"><span>Own classes and provision rates (otherwise the bank's)</span></label>
          @if (ownClasses) {
            @for (k of productClasses; track k.code) {
              <label>{{ k.code }} from (days)<input class="num" [name]="'pcd' + k.code" [(ngModel)]="k.min_days_past_due"></label>
              <label>{{ k.code }} provision (%)<input class="num" [name]="'pcp' + k.code" [(ngModel)]="k.provision_percent"></label>
            }
          }
          <div class="wide actions">@if (changing) { <button class="btn ghost" type="button" (click)="resetProduct()">Cancel</button> }
            <button class="btn" type="submit" [disabled]="busy()">Ask for approval</button></div>
        </form>
        <p class="muted small">Another finance officer approves. The fee is earned over the term (IFRS 9), a share on each due date.
          A rate change applies to new loans.</p>
      }
    </section>

    <section class="sheet" style="margin-top:16px">
      <h2>Classes and provisions</h2>
      <p class="muted small">Days past due count from the oldest unpaid instalment. The provision is a share of the outstanding principal.
        Confirm the thresholds and rates against the current BNR regulation on credit classification and provisioning.</p>
      <div class="table-wrap"><table>
        <thead><tr><th>Class</th><th class="num">From (days past due)</th><th class="num">Provision (%)</th></tr></thead>
        <tbody>@for (k of classes(); track k.code) {
          <tr><td>{{ k.name }}</td>
            <td class="num">@if (session.can('loan.classes.change')) { <input class="num" style="width:90px" [name]="'d' + k.code" [(ngModel)]="k.min_days_past_due"> } @else { {{ k.min_days_past_due }} }</td>
            <td class="num">@if (session.can('loan.classes.change')) { <input class="num" style="width:90px" [name]="'p' + k.code" [(ngModel)]="k.provision_percent"> } @else { {{ k.provision_percent }} }</td></tr>
        }</tbody></table></div>
      @if (session.can('loan.classes.change')) { <button class="btn ghost" type="button" style="margin-top:8px" (click)="saveClasses()" [disabled]="busy()">Ask to change</button> }
    </section>
  `,
})
export class LoansPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly rows = signal<LoanRow[]>([]);
  readonly book = signal<Portfolio | null>(null);
  readonly products = signal<LoanProduct[]>([]);
  readonly activeProducts = signal<LoanProduct[]>([]);
  readonly classes = signal<LoanClass[]>([]);
  readonly customers = signal<CustomerRow[]>([]);
  readonly accounts = signal<AccountRow[]>([]);
  readonly schedule = signal<LoanPreview | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly fmt = (v: string | number | null | undefined) => (v === null || v === undefined ? '' : amount(String(v)));
  readonly statuses = Object.entries(STATUS);
  readonly methods = Object.entries(METHODS);
  q = '';
  status = '';
  customerQuery = '';
  customerId = '';
  accountId = '';
  productCode = '';
  amt = '';
  term = '12';
  purpose = '';
  sector = 'PERSONAL';
  readonly sectors = Object.entries(SECTORS);
  changing = false;
  glPick: Record<string, string> = {};
  ownClasses = false;
  productClasses: LoanClass[] = [];
  readonly glRoles = signal<{ key: string; label: string; default: string; type: string }[]>([]);
  readonly glAccounts = signal<GlAccount[]>([]);
  np: Record<string, string> = { code: '', name: '', method: 'ANNUITY', interest_rate: '', fee_percent: '0', min_amount: '', max_amount: '',
    min_term: '1', max_term: '60', grace_months: '0' };

  ngOnInit(): void {
    this.load();
    this.api.portfolio().subscribe({ next: (b) => this.book.set(b) });
    this.api.loanProducts().subscribe({ next: (p) => { this.products.set(p); this.activeProducts.set(p.filter((x) => x.status === 'ACTIVE')); } });
    this.api.loanClasses().subscribe({ next: (c) => { this.classes.set(c); this.productClasses = c.map((k) => ({ ...k })); } });
    if (this.session.can('loan.product.manage')) {
      this.api.loanGlRoles().subscribe((r) => this.glRoles.set(r));
      this.api.glAccounts().subscribe((g) => this.glAccounts.set(g));
    }
  }

  load(): void {
    this.api.loans({ q: this.q || undefined, status: this.status || undefined }).subscribe({
      next: (r) => this.rows.set(r), error: (e) => this.error.set(errorText(e)),
    });
  }

  statusName(s: string): string { return STATUS[s] ?? s; }
  method(m: string): string { return METHODS[m] ?? m; }

  findCustomers(): void {
    this.api.customers({ q: this.customerQuery }).subscribe({ next: (r) => this.customers.set(r.items.filter((c) => c.status === 'ACTIVE')) });
  }

  loadAccounts(): void {
    this.accountId = '';
    if (!this.customerId) { this.accounts.set([]); return; }
    this.api.accounts({ customer: this.customerId }).subscribe({
      next: (r) => this.accounts.set(r.filter((a) => a.status === 'ACTIVE' && a.line !== 'FIXED_DEPOSIT')),
    });
  }

  preview(): void {
    this.error.set(null);
    this.api.previewLoan({ product_code: this.productCode, amount: clean(this.amt), term_months: Number(clean(this.term)) }).subscribe({
      next: (s) => this.schedule.set(s), error: (e) => this.error.set(errorText(e)),
    });
  }

  apply(): void {
    this.run(this.api.applyLoan({ customer_id: this.customerId || null, account_id: this.accountId || null, product_code: this.productCode,
      amount: clean(this.amt), term_months: Number(clean(this.term)), purpose: this.purpose, sector: this.sector }), (r) => {
      this.amt = '';
      this.purpose = '';
      this.schedule.set(null);
      return `Loan ${r.number} is waiting for a credit manager. Approval disburses it.`;
    });
  }

  newProduct(): void {
    const p: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(this.np)) {
      p[k] = ['min_term', 'max_term', 'grace_months'].includes(k) ? Number(clean(v)) : ['code', 'name', 'method', 'status'].includes(k) ? v : clean(v);
    }
    const gls: Record<string, string> = {};
    for (const [k, v] of Object.entries(this.glPick)) if (v) gls[k] = v;
    p['gls'] = gls;
    p['classes'] = this.ownClasses ? this.productClasses.map((k) => ({ code: k.code, min_days_past_due: Number(k.min_days_past_due),
      provision_percent: clean(String(k.provision_percent)) })) : [];
    const call = this.changing ? this.api.changeLoanProduct(String(this.np['code']), p) : this.api.newLoanProduct(p);
    this.run(call, () => { this.resetProduct(); return 'The product is waiting for another finance officer.'; });
  }

  ownGls(p: LoanProduct): number {
    return Object.values(p.gls ?? {}).filter((v) => !!v).length;
  }

  glsOfType(t: string): GlAccount[] {
    return this.glAccounts().filter((g) => g.type === t && g.postable && g.active && g.currency.trim() === 'RWF');
  }

  edit(p: LoanProduct): void {
    this.changing = true;
    this.np = { code: p.code, name: p.name, method: p.method, interest_rate: String(p.interest_rate), fee_percent: String(p.fee_percent),
      min_amount: String(p.min_amount), max_amount: String(p.max_amount), min_term: String(p.min_term), max_term: String(p.max_term),
      grace_months: String(p.grace_months), status: p.status };
    this.glPick = {};
    for (const [k, v] of Object.entries(p.gls ?? {})) this.glPick[k] = v ?? '';
    this.ownClasses = p.classes.length > 0;
    this.productClasses = (p.classes.length ? p.classes : this.classes()).map((k) => ({ ...k }));
  }

  resetProduct(): void {
    this.changing = false;
    this.np = { code: '', name: '', method: 'ANNUITY', interest_rate: '', fee_percent: '0', min_amount: '', max_amount: '',
      min_term: '1', max_term: '60', grace_months: '0' };
    this.glPick = {};
    this.ownClasses = false;
    this.productClasses = this.classes().map((k) => ({ ...k }));
  }

  saveClasses(): void {
    this.run(this.api.saveLoanClasses(this.classes().map((k) => ({ code: k.code, min_days_past_due: Number(k.min_days_past_due),
      provision_percent: clean(k.provision_percent) }))), () => 'The change is waiting for another finance officer.');
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.notice.set(done(r)); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(errorText(e)); },
    });
  }
}

/** One loan: its terms, schedule with what is paid, what is due now, its history; repay or write off. */
@Component({
  selector: 'cb-loan',
  imports: [FormsModule, RouterLink],
  template: `
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    @if (loan(); as l) {
      <div class="page-head"><div><h1>Loan {{ l.number }}</h1>
        <p class="muted"><a [routerLink]="['/customers', l.customer_id]">{{ l.customer }}</a> · {{ l.product }} {{ l.product_name }} · {{ statusName(l.status) }}
          @if (l.restructured) { · <span class="tag warn">restructured {{ l.restructure_count > 1 ? l.restructure_count + ' times' : '' }} on {{ l.restructured_on }}</span> }</p></div></div>
      <div class="cols">
        <section class="sheet">
          <h2>Terms</h2>
          <dl class="facts">
            <dt>Principal</dt><dd>{{ fmt(l.principal) }} RWF</dd>
            <dt>Rate</dt><dd>{{ l.interest_rate }}% a year · {{ method(l.method) }}</dd>
            <dt>Term</dt><dd>{{ l.term_months }} months{{ l.grace_months ? ', ' + l.grace_months + ' interest only' : '' }}</dd>
            <dt>Account</dt><dd><a [routerLink]="['/accounts', l.account_id]" class="ref">{{ l.account_number }}</a></dd>
            <dt>Disbursed</dt><dd>{{ l.disbursed_on ?? '—' }}</dd><dt>Maturity</dt><dd>{{ l.maturity_date ?? '—' }}</dd>
            <dt>Fee</dt><dd>{{ fmt(l.fee) }} RWF ({{ fmt(l.deferred_fee) }} not yet earned)</dd>
            <dt>Purpose</dt><dd>{{ l.purpose }}</dd>
          </dl>
        </section>
        <section class="sheet">
          <h2>Position</h2>
          <dl class="facts">
            <dt>Outstanding principal</dt><dd><b>{{ fmt(l.outstanding) }} RWF</b></dd>
            <dt>Due now</dt><dd>{{ fmt(l.due_now) }} RWF</dd>
            <dt>To settle today</dt><dd>{{ fmt(l.payoff) }} RWF</dd>
            <dt>Days past due</dt><dd>{{ l.days_past_due }} · {{ l.class_name }}</dd>
            <dt>Provision</dt><dd>{{ fmt(l.provision) }} RWF</dd>
            <dt>Security held</dt><dd>{{ fmt(l.collateral_value) }} RWF{{ l.cover_percent !== null ? ' · covers ' + l.cover_percent + '%' : '' }}</dd>
            @if (l.suspended !== '0' && l.suspended !== '0.00') { <dt>Interest in suspense</dt><dd>{{ fmt(l.suspended) }} RWF <span class="muted small">(not income until paid)</span></dd> }
          </dl>
          @if (l.status === 'ACTIVE' && session.can('loan.repay')) {
            <form class="row" style="margin-top:12px" (ngSubmit)="repay()">
              <label>Repay from the account (RWF)<input name="ramt" class="num" [(ngModel)]="amt" inputmode="decimal" required></label>
              <button class="btn" type="submit" style="align-self:flex-end" [disabled]="busy()">Repay</button>
            </form>
            <p class="muted small">Pays due interest, then due principal; anything more shortens the loan from the last instalment.</p>
          }
          @if (l.status === 'ACTIVE' && session.can('loan.write_off')) {
            <form class="row" style="margin-top:12px" (ngSubmit)="writeOff()">
              <label>Write-off reason<input name="wr" [(ngModel)]="reason" maxlength="200" required></label>
              <button class="btn danger" type="submit" style="align-self:flex-end" [disabled]="busy()">Ask to write off</button>
            </form>
          }
        </section>
      </div>
      <h2>Collateral and guarantors</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>Kind</th><th>Description</th><th>Reference</th><th>Guarantor / account</th><th class="num">Value</th><th>Status</th><th></th></tr></thead>
        <tbody>@for (k of l.collateral; track k.id) {
          <tr><td>{{ kindName(k.kind) }}</td><td>{{ k.description }}@if (k.valued_on) { <span class="muted small">valued {{ k.valued_on }}</span> }</td>
            <td class="small">{{ k.reference ?? '' }}</td>
            <td class="small">{{ k.guarantor_customer ?? k.guarantor_name ?? '' }}@if (k.account_number) { <span class="ref">{{ k.account_number }}</span> <span class="muted">(lien)</span> }</td>
            <td class="num">{{ fmt(k.value) }}</td><td><span class="tag" [class.ok]="k.status === 'ACTIVE'">{{ k.status === 'ACTIVE' ? 'Held' : 'Released' }}</span></td>
            <td>@if (k.status === 'ACTIVE' && l.status === 'ACTIVE' && session.can('loan.collateral')) {
              <button class="btn ghost small" type="button" (click)="release(k.id)">Ask to release</button> }</td></tr>
        } @empty { <tr><td colspan="7" class="muted">No security recorded.</td></tr> }</tbody></table></div>
      @if ((l.status === 'ACTIVE' || l.status === 'APPLIED') && session.can('loan.collateral')) {
        <form class="grid" (ngSubmit)="addCollateral()">
          <label>Kind<select name="ck" [(ngModel)]="col.kind">
            @for (k of kinds; track k[0]) { <option [value]="k[0]">{{ k[1] }}</option> }</select></label>
          <label class="wide">Description<input name="cd" [(ngModel)]="col.description" maxlength="300" required></label>
          <label>Value (RWF)<input name="cv" class="num" [(ngModel)]="col.value" inputmode="decimal" required></label>
          @if (col.kind === 'DEPOSIT') {
            <label>Account held (number or id)<input name="ca" [(ngModel)]="col.account" required></label>
          } @else if (col.kind === 'GUARANTEE') {
            <label>Guarantor customer (number or id, if a customer)<input name="cg" [(ngModel)]="col.guarantor"></label>
            <label>Or the guarantor's name<input name="cgn" [(ngModel)]="col.guarantor_name" maxlength="200"></label>
          } @else {
            <label>Reference (title deed, UPI, plate…)<input name="cr" [(ngModel)]="col.reference" maxlength="100"></label>
            <label>Valued on<input name="cvo" type="date" [(ngModel)]="col.valued_on"></label>
          }
          <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Record</button></div>
        </form>
        <p class="muted small">A deposit is held as a lien: the amount cannot be withdrawn until the loan is repaid or a credit manager approves its release.
          Everything is released when the loan is repaid.</p>
      }
      @if (l.status === 'ACTIVE' && session.can('loan.restructure')) {
        <h2>Restructure</h2>
        <form class="grid" (ngSubmit)="restructure()">
          <label>New rate (% a year)<input name="rr" class="num" [(ngModel)]="rs.interest_rate" inputmode="decimal" required></label>
          <label>New term (months, from today)<input name="rt" class="num" [(ngModel)]="rs.term_months" required></label>
          <label>Interest only (months)<input name="rg" class="num" [(ngModel)]="rs.grace_months"></label>
          <label class="wide">Reason<input name="rre" [(ngModel)]="rs.reason" maxlength="200" required></label>
          <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Ask the credit manager</button></div>
        </form>
        <p class="muted small">The principal still owed, overdue principal included, is spread over the new term. Interest already due stays due.
          The loan stays marked as restructured.</p>
      }
      @if (l.schedule.length) {
        <h2>Schedule</h2>
        <div class="table-wrap"><table>
          <thead><tr><th>#</th><th>Due</th><th class="num">Principal</th><th class="num">Interest</th><th class="num">Paid principal</th><th class="num">Paid interest</th><th></th></tr></thead>
          <tbody>@for (i of l.schedule; track i.n) {
            <tr><td>{{ i.n }}</td><td class="nowrap">{{ i.due_date }}</td><td class="num">{{ fmt(i.principal) }}</td><td class="num">{{ fmt(i.interest) }}</td>
              <td class="num">{{ fmt(i.paid_principal) }}</td><td class="num">{{ fmt(i.paid_interest) }}</td><td class="small muted">{{ state(i) }}</td></tr>
          }</tbody></table></div>
      }
      <h2>History</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>Day</th><th>What</th><th>Entry</th><th class="num">Amount</th></tr></thead>
        <tbody>@for (e of l.events; track $index) {
          <tr><td class="nowrap small">{{ e.business_date }}</td><td>{{ event(e.kind) }} <span class="muted small">{{ e.note }}</span></td>
            <td class="ref small">{{ e.ref }}</td><td class="num">{{ fmt(e.amount) }}</td></tr>
        }</tbody></table></div>
    }
  `,
})
export class LoanPage implements OnInit {
  private api = inject(Api);
  private route = inject(ActivatedRoute);
  readonly session = inject(Session);
  readonly loan = signal<Loan | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly fmt = (v: string | number | null | undefined) => (v === null || v === undefined ? '' : amount(String(v)));
  amt = '';
  reason = '';
  readonly kinds = [['LAND', 'Land'], ['BUILDING', 'Building'], ['VEHICLE', 'Vehicle'], ['EQUIPMENT', 'Equipment'], ['DEPOSIT', 'Deposit (lien)'],
    ['GUARANTEE', 'Guarantee'], ['OTHER', 'Other']];
  col: Record<string, string> = { kind: 'LAND', description: '', value: '', account: '', guarantor: '', guarantor_name: '', reference: '', valued_on: '' };
  rs: Record<string, string> = { interest_rate: '', term_months: '', grace_months: '0', reason: '' };

  kindName(k: string): string {
    return this.kinds.find((x) => x[0] === k)?.[1] ?? k;
  }

  addCollateral(): void {
    const id = this.loan()!.id;
    const c = this.col;
    const body: Record<string, unknown> = { kind: c['kind'], description: c['description'], value: clean(c['value']),
      reference: c['reference'] || null, valued_on: c['valued_on'] || null, guarantor_name: c['guarantor_name'] || null };
    const lookups: Observable<unknown>[] = [];
    const resolve = (v: string, key: string, kind: 'account' | 'customer') => {
      if (!v) return;
      if (/^[0-9a-f-]{36}$/i.test(v.trim())) { body[key] = v.trim(); return; }
      lookups.push(kind === 'account' ? this.api.accounts({ q: v.trim() }).pipe(map((r: AccountRow[]) => { body[key] = r.find((a) => a.number === v.trim())?.id ?? r[0]?.id; }))
        : this.api.customers({ q: v.trim() }).pipe(map((pg) => { const r = pg.items; body[key] = r.find((x) => x.number === v.trim())?.id ?? r[0]?.id; })));
    };
    if (c['kind'] === 'DEPOSIT') resolve(c['account'], 'account_id', 'account');
    if (c['kind'] === 'GUARANTEE') resolve(c['guarantor'], 'guarantor_customer_id', 'customer');
    const call = (lookups.length ? forkJoin(lookups) : of([])).pipe(switchMap(() => this.api.addCollateral(id, body)));
    this.run(call, () => { this.col = { ...this.col, description: '', value: '', account: '', guarantor: '', guarantor_name: '', reference: '' };
      return 'Recorded.'; });
  }

  release(item: string): void {
    const reason = prompt('Why release it before the loan is repaid?');
    if (!reason) return;
    this.run(this.api.releaseCollateral(this.loan()!.id, item, reason), () => 'The release is waiting for a credit manager.');
  }

  restructure(): void {
    const r = this.rs;
    this.run(this.api.restructureLoan(this.loan()!.id, { interest_rate: clean(r['interest_rate']), term_months: Number(r['term_months']),
      grace_months: Number(r['grace_months'] || 0), reason: r['reason'] }), () => { this.rs = { interest_rate: '', term_months: '', grace_months: '0', reason: '' };
      return 'The restructuring is waiting for a credit manager.'; });
  }

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.loan(this.route.snapshot.paramMap.get('id')!).subscribe({ next: (l) => this.loan.set(l), error: (e) => this.error.set(errorText(e)) });
  }

  statusName(s: string): string { return STATUS[s] ?? s; }
  method(m: string): string { return METHODS[m] ?? m; }
  event(k: string): string { return EVENTS[k] ?? k; }

  state(i: { principal: string; interest: string; paid_principal: string; paid_interest: string; interest_recognised: boolean }): string {
    const owed = Number(i.principal) + Number(i.interest) - Number(i.paid_principal) - Number(i.paid_interest);
    return owed <= 0.001 ? 'Paid' : i.interest_recognised ? 'Due' : '';
  }

  repay(): void {
    const id = this.loan()!.id;
    this.run(this.api.repayLoan(id, clean(this.amt)), (r) => { this.amt = ''; return `Repayment booked (${r.ref}).`; });
  }

  writeOff(): void {
    this.run(this.api.writeOffLoan(this.loan()!.id, this.reason), () => 'The write-off is waiting for finance.');
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.notice.set(done(r)); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(errorText(e)); },
    });
  }
}
