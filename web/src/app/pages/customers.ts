import { Component, OnInit, computed, inject, input, signal } from '@angular/core';
import { LowerCasePipe, TitleCasePipe } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { AccountRow, Api, Branch, Customer, CustomerInput, CustomerRow, FieldChange, OwnerInput, Risk, problem } from '../core/api';
import { Session } from '../core/session';
import { FIELD_NAMES, amount, message } from '../core/text';

/** Rwanda's provinces and their districts, for addresses. */
const DISTRICTS: Record<string, string[]> = {
  'Kigali City': ['Gasabo', 'Kicukiro', 'Nyarugenge'],
  'Northern': ['Burera', 'Gakenke', 'Gicumbi', 'Musanze', 'Rulindo'],
  'Southern': ['Gisagara', 'Huye', 'Kamonyi', 'Muhanga', 'Nyamagabe', 'Nyanza', 'Nyaruguru', 'Ruhango'],
  'Eastern': ['Bugesera', 'Gatsibo', 'Kayonza', 'Kirehe', 'Ngoma', 'Nyagatare', 'Rwamagana'],
  'Western': ['Karongi', 'Ngororero', 'Nyabihu', 'Nyamasheke', 'Rubavu', 'Rusizi', 'Rutsiro'],
};

/** Countries seen most at a Rwandan bank first; any other by its two-letter code. */
const COUNTRIES: [string, string][] = [
  ['RW', 'Rwanda'], ['UG', 'Uganda'], ['KE', 'Kenya'], ['TZ', 'Tanzania'], ['BI', 'Burundi'], ['CD', 'DR Congo'],
  ['SS', 'South Sudan'], ['ET', 'Ethiopia'], ['NG', 'Nigeria'], ['ZA', 'South Africa'], ['IN', 'India'], ['CN', 'China'],
  ['BE', 'Belgium'], ['FR', 'France'], ['DE', 'Germany'], ['GB', 'United Kingdom'], ['NL', 'Netherlands'], ['US', 'United States'],
  ['CA', 'Canada'], ['AE', 'United Arab Emirates'],
];

const DOCUMENT_KINDS: Record<string, string> = {
  NATIONAL_ID: 'National ID', PASSPORT: 'Passport', REFUGEE_ID: 'Refugee ID', OWNER_ID: "An owner's ID",
  CERTIFICATE_OF_INCORPORATION: 'Certificate of incorporation', TAX_CERTIFICATE: 'Tax certificate', PROOF_OF_ADDRESS: 'Proof of address',
  OTHER: 'Other',
};

const STATUS_NAMES: Record<string, string> = { PENDING: 'Waiting for compliance', ACTIVE: 'Active', REJECTED: 'Rejected', CLOSED: 'Closed' };
const ID_TYPES: Record<string, string> = { NATIONAL_ID: 'National ID', PASSPORT: 'Passport', REFUGEE_ID: 'Refugee ID' };

function riskClass(r: Risk): string {
  return r === 'HIGH' ? 'bad' : r === 'MEDIUM' ? 'warn' : 'good';
}

// ---------------------------------------------------------------------------------------------------------------

@Component({
  selector: 'cb-customers',
  imports: [FormsModule, RouterLink, TitleCasePipe],
  template: `
    <div class="page-head">
      <div><h1>Customers</h1><p class="muted">Individuals and companies. A new customer can be used once compliance approves their KYC.</p></div>
      @if (canOpen()) { <a class="btn" routerLink="/customers/new">Open a customer</a> }
    </div>
    <section class="sheet">
      <form class="grid" (ngSubmit)="search(1)">
        <label class="wide-2">Search<input name="q" [(ngModel)]="q" placeholder="Name, customer number, ID, phone, RDB or TIN" autofocus></label>
        <label>Status
          <select name="status" [(ngModel)]="status" (ngModelChange)="search(1)">
            <option value="">All</option><option value="PENDING">Waiting for compliance</option><option value="ACTIVE">Active</option>
            <option value="REJECTED">Rejected</option>
          </select>
        </label>
        <div class="row" style="align-self:end"><button class="btn" type="submit">Search</button></div>
      </form>
    </section>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    <div class="table-wrap">
      <table>
        <thead><tr><th>Number</th><th>Name</th><th>Identity</th><th>Phone</th><th>Risk</th><th>Status</th><th>Branch</th><th>KYC review</th></tr></thead>
        <tbody>
          @for (c of rows(); track c.id) {
            <tr class="link" (click)="open(c)">
              <td class="ref"><a [routerLink]="['/customers', c.id]" (click)="$event.stopPropagation()">{{ c.number }}</a></td>
              <td>{{ c.display_name }}<br><span class="muted small">{{ c.type === 'COMPANY' ? 'Company' : 'Individual' }}</span></td>
              <td class="ref">{{ c.id_number || c.registration_number }}</td>
              <td class="nowrap">{{ c.phone }}</td>
              <td><span class="tag {{ risk(c.risk_rating) }}">{{ c.risk_rating | titlecase }}</span>@if (c.pep) { <span class="tag bad">PEP</span> }</td>
              <td><span class="tag" [class.good]="c.status === 'ACTIVE'" [class.warn]="c.status === 'PENDING'" [class.bad]="c.status === 'REJECTED'">{{ statusName(c.status) }}</span></td>
              <td class="ref">{{ c.branch_code }}</td>
              <td class="nowrap">{{ c.kyc_review_due }}</td>
            </tr>
          } @empty { <tr><td colspan="8" class="empty">{{ loaded() ? 'No customers found.' : 'Loading…' }}</td></tr> }
        </tbody>
      </table>
    </div>
    @if (page() > 1 || more()) {
      <div class="actions">
        <button class="btn ghost" type="button" [disabled]="page() === 1" (click)="search(page() - 1)">Newer</button>
        <button class="btn ghost" type="button" [disabled]="!more()" (click)="search(page() + 1)">Older</button>
      </div>
    }
  `,
})
export class CustomersPage implements OnInit {
  private api = inject(Api);
  private router = inject(Router);
  private session = inject(Session);
  readonly rows = signal<CustomerRow[]>([]);
  readonly page = signal(1);
  readonly more = signal(false);
  readonly loaded = signal(false);
  readonly error = signal<string | null>(null);
  readonly canOpen = computed(() => this.session.has('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE'));
  readonly risk = riskClass;
  q = '';
  status = '';

  ngOnInit(): void {
    this.search(1);
  }

  search(page: number): void {
    this.error.set(null);
    this.api.customers({ q: this.q.trim(), status: this.status, page }).subscribe({
      next: (p) => { this.rows.set(p.items); this.page.set(p.page); this.more.set(p.more); this.loaded.set(true); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  open(c: CustomerRow): void {
    this.router.navigate(['/customers', c.id]);
  }

  statusName(s: string): string {
    return STATUS_NAMES[s] ?? s;
  }
}

// ---------------------------------------------------------------------------------------------------------------

function blankOwner(): OwnerInput {
  return { full_name: '', nationality: 'RW', id_type: 'NATIONAL_ID', id_number: '', date_of_birth: null, ownership_percent: '', pep: false };
}

function blankCustomer(type: 'INDIVIDUAL' | 'COMPANY', branch: string | null): CustomerInput {
  return {
    type, branch_id: branch, first_name: '', last_name: '', other_names: '', date_of_birth: null, gender: '', nationality: 'RW',
    id_type: 'NATIONAL_ID', id_number: '', id_expiry: null, occupation: '', employer: '', legal_name: '', trading_name: '',
    registration_number: '', tin: '', incorporation_date: null, industry: '', phone: '', email: '', country: 'RW', province: '',
    district: '', sector: '', cell: '', village: '', street: '', source_of_funds: '', expected_monthly_turnover: '', pep: false,
    pep_details: '', beneficial_owners: type === 'COMPANY' ? [blankOwner()] : [],
  };
}

/** A customer's record as the form's fields. */
function fromRecord(r: Customer): CustomerInput {
  const t = (k: string) => (r[k] === null || r[k] === undefined ? '' : String(r[k]));
  const d = (k: string) => (r[k] ? String(r[k]) : null);
  return {
    type: r.type, branch_id: null, first_name: t('first_name'), last_name: t('last_name'), other_names: t('other_names'),
    date_of_birth: d('date_of_birth'), gender: t('gender'), nationality: t('nationality') || 'RW', id_type: t('id_type') || 'NATIONAL_ID',
    id_number: t('id_number'), id_expiry: d('id_expiry'), occupation: t('occupation'), employer: t('employer'), legal_name: t('legal_name'),
    trading_name: t('trading_name'), registration_number: t('registration_number'), tin: t('tin'), incorporation_date: d('incorporation_date'),
    industry: t('industry'), phone: t('phone'), email: t('email'), country: t('country') || 'RW', province: t('province'),
    district: t('district'), sector: t('sector'), cell: t('cell'), village: t('village'), street: t('street'),
    source_of_funds: t('source_of_funds'), expected_monthly_turnover: t('expected_monthly_turnover'), pep: r.pep === true,
    pep_details: t('pep_details'),
    beneficial_owners: (r.beneficial_owners ?? []).map((o) => ({
      full_name: o.full_name, nationality: o.nationality, id_type: o.id_type, id_number: o.id_number,
      date_of_birth: o.date_of_birth ?? null, ownership_percent: String(Number(o.ownership_percent)), pep: o.pep === true,
    })),
  };
}

@Component({
  selector: 'cb-new-customer',
  imports: [FormsModule, RouterLink, LowerCasePipe],
  template: `
    <div class="page-head">
      @if (id()) {
        <div><h1>Change {{ editing() }}</h1><p class="muted">Change what the customer's documents show. Compliance approves before it applies.</p></div>
        <a class="btn ghost" [routerLink]="['/customers', id()]">Back to the record</a>
      } @else {
        <div><h1>Open a customer</h1><p class="muted">Check the original documents. Compliance approves before the customer can be used.</p></div>
        <a class="btn ghost" routerLink="/customers">Back to customers</a>
      }
    </div>
    @if (sent()) {
      <section class="sheet">
        <p class="alert ok">Change sent to compliance. It applies when they approve it.</p>
        <a class="btn" [routerLink]="['/customers', id()]">Back to the record</a>
      </section>
    } @else if (id() && !editing()) {
      <p class="empty">Loading…</p>
    } @else if (done(); as d) {
      <section class="sheet">
        <p class="alert ok">Customer <b class="ref">{{ d.number }}</b> saved, rated <b>{{ d.risk_rating | lowercase }} risk</b>. It now waits for compliance to approve.</p>
        <div class="row"><a class="btn" [routerLink]="['/customers', d.id]">Open the record</a>
          <button class="btn ghost" type="button" (click)="again()">Open another customer</button></div>
      </section>
    } @else {
      @if (!id()) {
      <div class="seg" role="radiogroup" aria-label="Type of customer">
        <button type="button" role="radio" [attr.aria-checked]="c.type === 'INDIVIDUAL'" [class.on]="c.type === 'INDIVIDUAL'" (click)="setType('INDIVIDUAL')">Individual</button>
        <button type="button" role="radio" [attr.aria-checked]="c.type === 'COMPANY'" [class.on]="c.type === 'COMPANY'" (click)="setType('COMPANY')">Company</button>
      </div>
      }
      <form (ngSubmit)="save()">
        @if (c.type === 'INDIVIDUAL') {
          <section class="sheet"><h2>Identity</h2>
            <div class="grid">
              <label>First name<input name="first" [(ngModel)]="c.first_name" maxlength="80" required></label>
              <label>Other names<input name="other" [(ngModel)]="c.other_names" maxlength="120"></label>
              <label>Last name<input name="last" [(ngModel)]="c.last_name" maxlength="80" required></label>
              <label>Date of birth<input name="dob" type="date" [(ngModel)]="c.date_of_birth" required></label>
              <label>Sex<select name="gender" [(ngModel)]="c.gender"><option value="">Not given</option><option value="F">Female</option><option value="M">Male</option></select></label>
              <label>Nationality<select name="nat" [(ngModel)]="c.nationality">@for (k of countries; track k[0]) { <option [value]="k[0]">{{ k[1] }}</option> }</select></label>
              <label>Document<select name="idt" [(ngModel)]="c.id_type">@for (t of idTypes; track t[0]) { <option [value]="t[0]">{{ t[1] }}</option> }</select></label>
              <label>Document number<input name="idn" class="ref" [(ngModel)]="c.id_number" maxlength="30" required [placeholder]="c.id_type === 'NATIONAL_ID' ? '16 digits' : ''"></label>
              <label>Expires<input name="idx" type="date" [(ngModel)]="c.id_expiry"></label>
              <label>Occupation<input name="occ" [(ngModel)]="c.occupation" maxlength="120"></label>
              <label>Employer<input name="emp" [(ngModel)]="c.employer" maxlength="120"></label>
            </div>
          </section>
        } @else {
          <section class="sheet"><h2>Company</h2>
            <div class="grid">
              <label class="wide-2">Legal name<input name="legal" [(ngModel)]="c.legal_name" maxlength="200" required></label>
              <label>Trading name<input name="trading" [(ngModel)]="c.trading_name" maxlength="200"></label>
              <label>RDB registration number<input name="reg" class="ref" [(ngModel)]="c.registration_number" maxlength="30" required></label>
              <label>TIN<input name="tin" class="ref" [(ngModel)]="c.tin" maxlength="9" inputmode="numeric" placeholder="9 digits"></label>
              <label>Incorporated<input name="inc" type="date" [(ngModel)]="c.incorporation_date"></label>
              <label>Industry<input name="industry" [(ngModel)]="c.industry" maxlength="120"></label>
            </div>
          </section>
          <section class="sheet"><h2>Beneficial owners</h2>
            <p class="muted small">Everyone who owns 25% or more, or controls the company in another way.</p>
            @for (o of c.beneficial_owners; track $index; let i = $index) {
              <div class="grid owner">
                <label class="wide-2">Full name<input [name]="'on' + i" [(ngModel)]="o.full_name" maxlength="160" required></label>
                <label>Nationality<select [name]="'onat' + i" [(ngModel)]="o.nationality">@for (k of countries; track k[0]) { <option [value]="k[0]">{{ k[1] }}</option> }</select></label>
                <label>Document<select [name]="'oidt' + i" [(ngModel)]="o.id_type">@for (t of idTypes; track t[0]) { <option [value]="t[0]">{{ t[1] }}</option> }</select></label>
                <label>Document number<input [name]="'oidn' + i" class="ref" [(ngModel)]="o.id_number" maxlength="30" required></label>
                <label>Date of birth<input [name]="'odob' + i" type="date" [(ngModel)]="o.date_of_birth"></label>
                <label>Owns (%)<input [name]="'op' + i" class="num" [(ngModel)]="o.ownership_percent" inputmode="decimal" required></label>
                <label class="check" style="align-self:end"><input type="checkbox" [name]="'opep' + i" [(ngModel)]="o.pep"> Politically exposed</label>
                @if (c.beneficial_owners.length > 1) {
                  <div style="align-self:end"><button class="btn ghost small" type="button" (click)="c.beneficial_owners.splice(i, 1)">Remove</button></div>
                }
              </div>
            }
            <button class="btn ghost small" type="button" (click)="c.beneficial_owners.push(blankOwner())" [disabled]="c.beneficial_owners.length >= 20">Add an owner</button>
          </section>
        }
        <section class="sheet"><h2>Contact and address</h2>
          <div class="grid">
            <label>Phone<input name="phone" [(ngModel)]="c.phone" inputmode="tel" placeholder="07… or +…" maxlength="20"></label>
            <label>Email<input name="email" type="email" [(ngModel)]="c.email" maxlength="254"></label>
            <label>Country<select name="country" [(ngModel)]="c.country">@for (k of countries; track k[0]) { <option [value]="k[0]">{{ k[1] }}</option> }</select></label>
            @if (c.country === 'RW') {
              <label>Province<select name="prov" [(ngModel)]="c.province" (ngModelChange)="c.district = ''"><option value="">Choose…</option>@for (p of provinces; track p) { <option [value]="p">{{ p }}</option> }</select></label>
              <label>District<select name="dist" [(ngModel)]="c.district" [disabled]="!c.province"><option value="">Choose…</option>@for (d of districts(); track d) { <option [value]="d">{{ d }}</option> }</select></label>
              <label>Sector<input name="sector" [(ngModel)]="c.sector" maxlength="60"></label>
              <label>Cell<input name="cell" [(ngModel)]="c.cell" maxlength="60"></label>
              <label>Village<input name="village" [(ngModel)]="c.village" maxlength="60"></label>
            }
            <label class="wide-2">Street and house<input name="street" [(ngModel)]="c.street" maxlength="200"></label>
          </div>
        </section>
        <section class="sheet"><h2>Money and risk</h2>
          <div class="grid">
            <label class="wide-2">Source of funds<input name="funds" [(ngModel)]="c.source_of_funds" maxlength="200" required placeholder="Salary, business income, pension…"></label>
            <label>Expected monthly turnover (RWF)<input name="turnover" class="num" [(ngModel)]="c.expected_monthly_turnover" inputmode="decimal"></label>
            @if (!id()) { <label>Branch<select name="branch" [(ngModel)]="c.branch_id"><option [ngValue]="null">Choose…</option>@for (b of branches(); track b.id) { <option [ngValue]="b.id">{{ b.code }} · {{ b.name }}</option> }</select></label> }
            <label class="check wide"><input type="checkbox" name="pep" [(ngModel)]="c.pep"> {{ c.type === 'COMPANY' ? 'The company is controlled by a politically exposed person' : 'Politically exposed person (PEP), or a close family member or associate of one' }}</label>
            @if (c.pep) { <label class="wide">What makes them politically exposed<input name="pepd" [(ngModel)]="c.pep_details" maxlength="300" required placeholder="Role, institution, since when"></label> }
          </div>
          <p class="muted small" style="margin:12px 0 0">The risk rating is worked out when you save: politically exposed persons are always high risk.</p>
        </section>
        @if (id()) {
          <section class="sheet"><h2>Why</h2>
            <label>Reason for the change<input name="reason" [(ngModel)]="reason" maxlength="300" required placeholder="e.g. new national ID card, moved house, shares sold"></label>
          </section>
        }
        @if (error()) { <p class="alert error" role="alert">{{ error() }}@if (errorField()) { <span class="muted"> ({{ errorField() }})</span> }</p> }
        <div class="actions">
          <a class="btn ghost" [routerLink]="id() ? ['/customers', id()] : '/customers'">Cancel</a>
          <button class="btn" type="submit" [disabled]="busy() || (!!id() && !reason.trim())">{{ id() ? 'Send the change to compliance' : 'Save and send to compliance' }}</button>
        </div>
      </form>
    }
  `,
})
export class NewCustomerPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  /** Set when changing an existing customer (route customers/:id/change). */
  readonly id = input<string | undefined>(undefined);
  readonly editing = signal<string | null>(null);
  readonly sent = signal(false);
  reason = '';
  readonly branches = signal<Branch[]>([]);
  readonly error = signal<string | null>(null);
  readonly errorField = signal<string | null>(null);
  readonly busy = signal(false);
  readonly done = signal<{ id: string; number: string; risk_rating: Risk } | null>(null);
  readonly countries = COUNTRIES;
  readonly idTypes = Object.entries(ID_TYPES);
  readonly provinces = Object.keys(DISTRICTS);
  readonly blankOwner = blankOwner;
  c: CustomerInput = blankCustomer('INDIVIDUAL', null);

  ngOnInit(): void {
    this.c.branch_id = this.session.me()?.branch?.id ?? null;
    this.api.branches().subscribe((b) => this.branches.set(b.filter((x) => x.active)));
    const id = this.id();
    if (id) {
      this.api.customer(id).subscribe({
        next: (r) => { this.c = fromRecord(r); this.editing.set(`${r.display_name} (${r.number})`); },
        error: (e) => this.error.set(message(problem(e).code)),
      });
    }
  }

  districts(): string[] {
    return DISTRICTS[this.c.province ?? ''] ?? [];
  }

  setType(type: 'INDIVIDUAL' | 'COMPANY'): void {
    if (this.c.type !== type) {
      this.c = { ...blankCustomer(type, this.c.branch_id), phone: this.c.phone, email: this.c.email };
      this.error.set(null);
    }
  }

  again(): void {
    this.done.set(null);
    this.c = blankCustomer(this.c.type, this.c.branch_id);
  }

  save(): void {
    const clean = (v: string | null) => (v === null || v.trim() === '' ? null : v.trim());
    const c = this.c;
    const body: CustomerInput = {
      ...c,
      first_name: clean(c.first_name), last_name: clean(c.last_name), other_names: clean(c.other_names), gender: clean(c.gender),
      id_number: clean(c.id_number), id_expiry: clean(c.id_expiry), date_of_birth: clean(c.date_of_birth), occupation: clean(c.occupation),
      employer: clean(c.employer), legal_name: clean(c.legal_name), trading_name: clean(c.trading_name),
      registration_number: clean(c.registration_number), tin: clean(c.tin), incorporation_date: clean(c.incorporation_date),
      industry: clean(c.industry), phone: clean(c.phone), email: clean(c.email), province: clean(c.province), district: clean(c.district),
      sector: clean(c.sector), cell: clean(c.cell), village: clean(c.village), street: clean(c.street),
      expected_monthly_turnover: clean(c.expected_monthly_turnover)?.replace(/[,\s]/g, '') ?? null,
      pep_details: c.pep ? clean(c.pep_details) : null, source_of_funds: c.source_of_funds.trim(),
      beneficial_owners: c.type === 'COMPANY'
        ? c.beneficial_owners.map((o) => ({ ...o, full_name: o.full_name.trim(), id_number: o.id_number.trim(), date_of_birth: clean(o.date_of_birth), ownership_percent: o.ownership_percent.trim() }))
        : [],
    };
    this.busy.set(true);
    this.error.set(null);
    this.errorField.set(null);
    const id = this.id();
    const call: Observable<unknown> = id ? this.api.changeCustomer(id, this.reason.trim(), body) : this.api.openCustomer(body);
    call.subscribe({
      next: (r) => { this.busy.set(false); if (id) this.sent.set(true); else this.done.set(r as { id: string; number: string; risk_rating: Risk }); window.scrollTo(0, 0); },
      error: (e) => {
        this.busy.set(false);
        const p = problem(e);
        this.error.set(message(p.code === 'invalid' ? 'invalid' : p.code));
        this.errorField.set(p.code === 'duplicate_customer' ? `existing customer ${p.field}` : p.field ? p.field.replace(/_/g, ' ').replace(/\./g, ' ') : null);
        window.scrollTo(0, document.body.scrollHeight);
      },
    });
  }
}

// ---------------------------------------------------------------------------------------------------------------

@Component({
  selector: 'cb-customer',
  imports: [FormsModule, RouterLink, TitleCasePipe],
  template: `
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    @if (exemptNotice()) { <p class="alert ok">{{ exemptNotice() }}</p> }
    @if (customer(); as c) {
      <div class="page-head">
        <div>
          <p class="muted small" style="margin:0"><a routerLink="/customers">Customers</a> / <span class="ref">{{ c.number }}</span></p>
          <h1>{{ c.display_name }}</h1>
          <div class="row">
            <span class="tag" [class.good]="c.status === 'ACTIVE'" [class.warn]="c.status === 'PENDING'" [class.bad]="c.status === 'REJECTED'">{{ statusName(c.status) }}</span>
            <span class="tag {{ risk(c.risk_rating) }}">{{ c.risk_rating | titlecase }} risk</span>
            @if (c.pep) { <span class="tag bad">Politically exposed</span> }
            @if (c.tax_exempt) { <span class="tag">Exempt from withholding tax</span> }
            <span class="muted small">{{ c.type === 'COMPANY' ? 'Company' : 'Individual' }} · {{ c.branch_code }} {{ c.branch_name }}</span>
            @if (c.status === 'ACTIVE' && canExempt()) {
              <button class="btn ghost small" type="button" (click)="exemption(c.id, !c.tax_exempt)">{{ c.tax_exempt ? 'End tax exemption' : 'Exempt from withholding tax' }}</button>
            }
          </div>
        </div>
      </div>
      @if (c.pending_change; as pc) {
        <section class="sheet">
          <h2>A change is waiting for compliance</h2>
          <p class="muted small">Asked by {{ pc.maker_name }} · {{ when(pc.created_at) }} · “{{ pc.reason }}”</p>
          <div class="table-wrap"><table>
            <thead><tr><th>Field</th><th>Now</th><th>After the change</th></tr></thead>
            <tbody>@for (ch of pc.changes; track ch.field) { <tr><td>{{ field(ch) }}</td><td>{{ ch.before }}</td><td><b>{{ ch.after }}</b></td></tr> }</tbody>
          </table></div>
          @if (canApprove()) { <p class="small" style="margin:10px 0 0"><a routerLink="/approvals">Go to approvals</a></p> }
        </section>
      } @else if (c.status === 'ACTIVE' && canChange()) {
        <div class="actions" style="margin:-4px 0 12px"><a class="btn ghost" [routerLink]="['/customers', c.id, 'change']">Request a change</a></div>
      }
      @if (c.status === 'PENDING') {
        <p class="alert warn">Waiting for compliance to approve. @if (canApprove()) { <a routerLink="/approvals">Go to approvals</a> }</p>
      }
      @if (c.status === 'REJECTED') { <p class="alert error">Not opened: {{ c.rejection_reason }}</p> }

      <div class="cols">
        <section class="sheet">
          <h2>{{ c.type === 'COMPANY' ? 'Company' : 'Identity' }}</h2>
          <dl class="facts">
            @for (f of facts(c); track f[0]) { <dt>{{ f[0] }}</dt><dd [class.ref]="f[2]">{{ f[1] }}</dd> }
          </dl>
        </section>
        <section class="sheet">
          <h2>Contact and address</h2>
          <dl class="facts">
            @for (f of contact(c); track f[0]) { <dt>{{ f[0] }}</dt><dd>{{ f[1] }}</dd> }
          </dl>
        </section>
        <section class="sheet">
          <h2>KYC and risk</h2>
          <dl class="facts">
            <dt>Risk rating</dt><dd><span class="tag {{ risk(c.risk_rating) }}">{{ c.risk_rating | titlecase }}</span></dd>
            <dt>Why</dt><dd>@for (r of c.risk_reasons; track r) { {{ r }}<br> } @empty { Nothing raises the risk }</dd>
            @if (c.pep) { <dt>Politically exposed</dt><dd>{{ c['pep_details'] }}</dd> }
            <dt>Source of funds</dt><dd>{{ c['source_of_funds'] }}</dd>
            @if (c['expected_monthly_turnover']) { <dt>Expected turnover</dt><dd class="num" style="text-align:left">{{ fmt(c['expected_monthly_turnover']) }} RWF a month</dd> }
            <dt>KYC review due</dt><dd>{{ c.kyc_review_due || 'Set when approved' }}</dd>
          </dl>
        </section>
        <section class="sheet">
          <h2>Record</h2>
          <dl class="facts">
            <dt>Opened by</dt><dd>{{ c.created_by_name }} · {{ when(c.created_at) }}</dd>
            @if (c.approved_by_name) { <dt>Approved by</dt><dd>{{ c.approved_by_name }} · {{ when(c.approved_at) }}</dd> }
            @if (c.approval && c.approval.status === 'REJECTED') { <dt>Rejected by</dt><dd>{{ c.approval.checker_name }} · {{ when(c.approval.decided_at) }}</dd> }
          </dl>
          <p class="muted small" style="margin:10px 0 0">Every look at this record is kept in the audit log.</p>
        </section>
      </div>
      <div class="page-head" style="margin:8px 0 10px"><h2 style="margin:0">Accounts</h2>
        @if (c.status === 'ACTIVE' && canOpenAccount()) { <a class="btn ghost small" [routerLink]="['/customers', c.id, 'open-account']">Open an account</a> }</div>
      <div class="table-wrap" style="margin-bottom:16px">
        <table>
          <thead><tr><th>Account</th><th>Product</th><th>Status</th><th class="num">Balance (RWF)</th></tr></thead>
          <tbody>
            @for (x of accounts(); track x.id) {
              <tr><td class="ref nowrap"><a [routerLink]="['/accounts', x.id]">{{ accNum(x.number) }}</a></td><td class="small">{{ x.product_name }}</td>
                <td class="small">{{ x.status }}</td><td class="num">{{ fmt(x.balance) }}</td></tr>
            } @empty { <tr><td colspan="4" class="empty">No accounts yet.</td></tr> }
          </tbody>
        </table>
      </div>
      <h2 style="margin-top:8px">Documents</h2>
      <div class="table-wrap" style="margin-bottom:12px">
        <table>
          <thead><tr><th>Document</th><th>File</th><th class="num">Size</th><th>Added by</th><th></th></tr></thead>
          <tbody>
            @for (d of c.documents; track d.id) {
              <tr><td>{{ kindName(d.kind) }}@if (d.description) { <br><span class="muted small">{{ d.description }}</span> }</td>
                <td class="small">{{ d.file_name }}</td><td class="num small">{{ size(d.size_bytes) }}</td>
                <td class="small">{{ d.uploaded_by }}<br><span class="muted">{{ when(d.uploaded_at) }}</span></td>
                <td class="num"><a class="btn ghost small" [href]="'/api/customers/' + c.id + '/documents/' + d.id" target="_blank" rel="noopener">{{ d.content_type === 'application/pdf' ? 'Download' : 'View' }}</a></td></tr>
            } @empty { <tr><td colspan="5" class="empty">No documents yet.</td></tr> }
          </tbody>
        </table>
      </div>
      @if (canChange() && (c.status === 'ACTIVE' || c.status === 'PENDING')) {
        <section class="sheet">
          <form class="grid" (ngSubmit)="upload(c)">
            <label>Document<select name="dkind" [(ngModel)]="docKind">@for (k of documentKinds; track k[0]) { <option [value]="k[0]">{{ k[1] }}</option> }</select></label>
            <label>Note<input name="ddesc" [(ngModel)]="docNote" maxlength="200" placeholder="e.g. front and back"></label>
            <label>File (PDF, JPEG or PNG, up to 5 MB)<input #picker type="file" name="dfile" accept="application/pdf,image/jpeg,image/png" (change)="pick(picker.files)"></label>
            <div class="row" style="align-self:end"><button class="btn" type="submit" [disabled]="busy() || !docFile">Add the document</button></div>
          </form>
          @if (docError()) { <p class="alert error" style="margin:12px 0 0">{{ docError() }}</p> }
          <p class="muted small" style="margin:10px 0 0">Stored encrypted. Documents are never changed or removed: add a better scan alongside.</p>
        </section>
      }
      @if (c.type === 'COMPANY') {
        <h2 style="margin-top:8px">Beneficial owners</h2>
        <div class="table-wrap">
          <table>
            <thead><tr><th>Name</th><th>Nationality</th><th>Document</th><th>Born</th><th class="num">Owns</th><th></th></tr></thead>
            <tbody>
              @for (o of c.beneficial_owners; track $index) {
                <tr><td>{{ o.full_name }}</td><td>{{ o.nationality }}</td><td class="ref">{{ idType(o.id_type) }} {{ o.id_number }}</td>
                  <td>{{ o.date_of_birth }}</td><td class="num">{{ o.ownership_percent }}%</td>
                  <td>@if (o.pep) { <span class="tag bad">PEP</span> }</td></tr>
              }
            </tbody>
          </table>
        </div>
      }
    }
  `,
})
export class CustomerPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly id = input.required<string>();
  readonly customer = signal<Customer | null>(null);
  readonly error = signal<string | null>(null);
  readonly canApprove = computed(() => this.session.has('COMPLIANCE'));
  readonly canChange = computed(() => this.session.has('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE'));
  readonly risk = riskClass;

  readonly accounts = signal<AccountRow[]>([]);
  readonly canOpenAccount = computed(() => this.session.has('CUSTOMER_SERVICE', 'BRANCH_MANAGER'));
  readonly canExempt = computed(() => this.session.has('CUSTOMER_SERVICE', 'COMPLIANCE'));
  readonly exemptNotice = signal<string | null>(null);
  readonly accNum = (n: string) => (n && n.length === 12 ? `${n.slice(0, 4)} ${n.slice(4, 8)} ${n.slice(8)}` : n);
  readonly documentKinds = Object.entries(DOCUMENT_KINDS);
  readonly busy = signal(false);
  readonly docError = signal<string | null>(null);

  exemption(id: string, exempt: boolean): void {
    const reason = prompt(exempt ? 'Why is this customer exempt (e.g. the RRA exemption letter)?' : 'Why does the exemption end?');
    if (!reason || !reason.trim()) return;
    this.api.taxExemption(id, exempt, reason.trim()).subscribe({
      next: () => this.exemptNotice.set('Sent to finance for approval.'),
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }
  docKind = 'NATIONAL_ID';
  docNote = '';
  docFile: File | null = null;

  kindName(k: string): string {
    return DOCUMENT_KINDS[k] ?? k;
  }

  size(bytes: number): string {
    return bytes < 1024 * 1024 ? `${Math.max(1, Math.round(bytes / 1024))} KB` : `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  }

  pick(files: FileList | null): void {
    this.docFile = files && files.length ? files[0] : null;
    this.docError.set(this.docFile && this.docFile.size > 5 * 1024 * 1024 ? message('file_too_large') : null);
  }

  upload(c: Customer): void {
    if (!this.docFile) return;
    this.busy.set(true);
    this.docError.set(null);
    this.api.addDocument(c.id, this.docKind, this.docNote, this.docFile).subscribe({
      next: () => { this.busy.set(false); this.docNote = ''; this.docFile = null; this.reload(); },
      error: (e) => { this.busy.set(false); this.docError.set(message(problem(e).code)); },
    });
  }

  reload(): void {
    this.api.customer(this.id()).subscribe({ next: (c) => this.customer.set(c), error: (e) => this.error.set(message(problem(e).code)) });
  }

  field(ch: FieldChange): string {
    return FIELD_NAMES[ch.field] ?? ch.field;
  }

  ngOnInit(): void {
    this.api.accounts({ customer: this.id() }).subscribe({ next: (a) => this.accounts.set(a), error: () => undefined });
    this.api.customer(this.id()).subscribe({ next: (c) => this.customer.set(c), error: (e) => this.error.set(message(problem(e).code)) });
  }

  statusName(s: string): string {
    return STATUS_NAMES[s] ?? s;
  }

  idType(t: unknown): string {
    return ID_TYPES[String(t)] ?? String(t);
  }

  fmt(v: unknown): string {
    return amount(String(v));
  }

  when(v: unknown): string {
    return v ? String(v).slice(0, 16).replace('T', ' ') : '';
  }

  /** [label, value, set in the fixed-width face] for what is on file. */
  facts(c: Customer): [string, string, boolean][] {
    const out: [string, string, boolean][] = [];
    const add = (label: string, v: unknown, ref = false) => { if (v !== null && v !== undefined && v !== '') out.push([label, String(v), ref]); };
    add('Customer number', c.number, true);
    if (c.type === 'INDIVIDUAL') {
      add('Date of birth', c['date_of_birth']);
      add('Sex', c['gender'] === 'F' ? 'Female' : c['gender'] === 'M' ? 'Male' : null);
      add('Nationality', c['nationality']);
      add(this.idType(c['id_type']), c['id_number'], true);
      add('Document expires', c['id_expiry']);
      add('Occupation', c['occupation']);
      add('Employer', c['employer']);
    } else {
      add('Trading name', c['trading_name']);
      add('RDB registration', c['registration_number'], true);
      add('TIN', c['tin'], true);
      add('Incorporated', c['incorporation_date']);
      add('Industry', c['industry']);
    }
    return out;
  }

  contact(c: Customer): [string, string][] {
    const place = [c['village'], c['cell'], c['sector'], c['district'], c['province']].filter((x) => x).join(', ');
    const out: [string, string][] = [];
    if (c['phone']) out.push(['Phone', String(c['phone'])]);
    if (c['email']) out.push(['Email', String(c['email'])]);
    if (place) out.push(['Address', place]);
    if (c['street']) out.push(['Street', String(c['street'])]);
    out.push(['Country', String(c['country'])]);
    return out;
  }
}
