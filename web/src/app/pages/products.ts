import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Api, Charge, GlAccount, Product, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

const LINES: Record<string, string> = { CURRENT: 'Current account', SAVINGS: 'Savings account', FIXED_DEPOSIT: 'Fixed deposit' };

interface ProductForm {
  id?: string; code: string; name: string; line: string; balance_gl_code: string; interest_gl_code: string; interest_rate: string;
  capitalise: string; min_balance: string; min_opening: string; dormant_after_days: string; term_days: string; charge_codes: Set<string>; status: string;
  currency: string; tier_method: string; tiers: string;
}
interface ChargeForm {
  id?: string; code: string; name: string; kind: string; event: string; flat_amount: string; percent: string; min_amount: string;
  max_amount: string; income_gl_code: string; active: boolean;
}

/** The product builder: products put together from parts, and the charges attached to them. Changes wait for another finance officer. */
@Component({
  selector: 'cb-products',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Products and charges</h1><p class="muted">Each product names the GL accounts behind it. New products and every change wait for another finance officer.</p></div>
      @if (canEdit()) {
        <div class="row"><button class="btn ghost" type="button" (click)="newCharge()">New charge</button><button class="btn" type="button" (click)="newProduct()">New product</button></div>
      }
    </div>
    @if (notice()) { <p class="alert ok">{{ notice() }} <a routerLink="/approvals">Approvals</a></p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }

    @if (pf(); as f) {
      <section class="sheet">
        <h2>{{ f.id ? 'Change ' + f.code : 'New product' }}</h2>
        <form (ngSubmit)="saveProduct(f)">
          <div class="grid">
            <label>Code<input name="pcode" class="ref" [(ngModel)]="f.code" [disabled]="!!f.id" maxlength="20" placeholder="SAV-ORD" required></label>
            <label class="wide-2">Name<input name="pname" [(ngModel)]="f.name" maxlength="120" required></label>
            <label>Product line<select name="pline" [(ngModel)]="f.line" [disabled]="!!f.id" (ngModelChange)="lineChanged(f)">
              @for (l of lines; track l[0]) { <option [value]="l[0]">{{ l[1] }}</option> }</select></label>
            <label>Currency<select name="pccy" [(ngModel)]="f.currency" [disabled]="!!f.id">
              @for (c of currencies(); track c) { <option [value]="c">{{ c }}</option> }</select></label>
            <label>Balances GL (liability, system only)<select name="pbgl" [(ngModel)]="f.balance_gl_code" required>
              <option value="">Choose…</option>@for (g of gls('LIABILITY', true, f.currency); track g.id) { <option [value]="g.code">{{ g.code }} · {{ g.name }}</option> }</select></label>
            <label>Interest rate (% a year)<input name="prate" class="num" [(ngModel)]="f.interest_rate" inputmode="decimal"></label>
            @if (f.line !== 'FIXED_DEPOSIT') {
              <label>Tiered rates<select name="ptier" [(ngModel)]="f.tier_method"><option value="NONE">No tiers (one rate)</option>
                <option value="LEVEL">By level: the whole balance at its tier's rate</option><option value="BAND">By band: each slice at its own rate</option></select></label>
              @if (f.tier_method !== 'NONE') {
                <label>Tiers (from balance:rate, …)<input name="ptiers" [(ngModel)]="f.tiers" placeholder="0:2, 1000000:4, 10000000:6"></label>
              }
            }
            <label>Interest expense GL<select name="pigl" [(ngModel)]="f.interest_gl_code">
              <option value="">None</option>@for (g of gls('EXPENSE', false); track g.id) { <option [value]="g.code">{{ g.code }} · {{ g.name }}</option> }</select></label>
            <label>Interest is added<select name="pcap" [(ngModel)]="f.capitalise">
              @if (f.line === 'FIXED_DEPOSIT') { <option value="AT_MATURITY">At maturity</option> } @else { <option value="MONTHLY">Every month end</option><option value="NONE">Never (no interest)</option> }
            </select></label>
            <label>Minimum balance (RWF)<input name="pminb" class="num" [(ngModel)]="f.min_balance" inputmode="decimal"></label>
            <label>Minimum opening amount (RWF)<input name="pmino" class="num" [(ngModel)]="f.min_opening" inputmode="decimal"></label>
            @if (f.line === 'FIXED_DEPOSIT') {
              <label>Term (days)<input name="pterm" class="num" [(ngModel)]="f.term_days" inputmode="numeric" required></label>
            } @else {
              <label>Dormant after (days without activity)<input name="pdorm" class="num" [(ngModel)]="f.dormant_after_days" inputmode="numeric" placeholder="e.g. 365"></label>
            }
            @if (f.id) { <label>Status<select name="pstatus" [(ngModel)]="f.status"><option value="ACTIVE">Active</option><option value="RETIRED">Retired (no new accounts)</option></select></label> }
          </div>
          @if (f.line !== 'FIXED_DEPOSIT') {
            <h2 style="margin-top:16px">Charges</h2>
            <div class="weekdays">
              @for (c of activeCharges(); track c.id) {
                <label class="check"><input type="checkbox" [name]="'pc' + c.code" [checked]="f.charge_codes.has(c.code)" (change)="toggleCharge(f, c.code)"> {{ c.code }} · {{ c.name }}</label>
              } @empty { <span class="muted small">No charges yet.</span> }
            </div>
          }
          <div class="actions"><button class="btn ghost" type="button" (click)="pf.set(null)">Cancel</button>
            <button class="btn" type="submit" [disabled]="busy()">Send for authorisation</button></div>
        </form>
      </section>
    }

    @if (cf(); as f) {
      <section class="sheet">
        <h2>{{ f.id ? 'Change ' + f.code : 'New charge' }}</h2>
        <form class="grid" (ngSubmit)="saveCharge(f)">
          <label>Code<input name="ccode" class="ref" [(ngModel)]="f.code" [disabled]="!!f.id" maxlength="20" placeholder="TRF-FEE" required></label>
          <label class="wide-2">Name<input name="cname" [(ngModel)]="f.name" maxlength="120" required></label>
          <label>When<select name="ckind" [(ngModel)]="f.kind"><option value="TRANSACTION">On each movement</option><option value="MONTHLY">Every month end</option></select></label>
          @if (f.kind === 'TRANSACTION') {
            <label>Movement<select name="cevent" [(ngModel)]="f.event"><option value="TRANSFER_OUT">Transfer out</option><option value="WITHDRAWAL">Cash withdrawal</option></select></label>
          }
          <label>Flat amount (RWF)<input name="cflat" class="num" [(ngModel)]="f.flat_amount" inputmode="decimal"></label>
          <label>Percentage of the amount<input name="cpct" class="num" [(ngModel)]="f.percent" inputmode="decimal"></label>
          <label>Minimum (RWF)<input name="cmin" class="num" [(ngModel)]="f.min_amount" inputmode="decimal"></label>
          <label>Maximum (RWF)<input name="cmax" class="num" [(ngModel)]="f.max_amount" inputmode="decimal"></label>
          <label>Income GL<select name="cgl" [(ngModel)]="f.income_gl_code" required>
            <option value="">Choose…</option>@for (g of gls('INCOME', false); track g.id) { <option [value]="g.code">{{ g.code }} · {{ g.name }}</option> }</select></label>
          @if (f.id) { <label class="check" style="align-self:end"><input type="checkbox" name="cactive" [(ngModel)]="f.active"> Active</label> }
          <div class="wide actions"><button class="btn ghost" type="button" (click)="cf.set(null)">Cancel</button>
            <button class="btn" type="submit" [disabled]="busy()">Send for authorisation</button></div>
        </form>
      </section>
    }

    <h2>Products</h2>
    <div class="table-wrap" style="margin-bottom:20px">
      <table>
        <thead><tr><th>Code</th><th>Name</th><th>Line</th><th>Balances GL</th><th class="num">Rate</th><th class="num">Min balance</th><th>Term / dormancy</th><th>Charges</th><th class="num">Accounts</th><th></th></tr></thead>
        <tbody>
          @for (p of products(); track p.id) {
            <tr><td class="ref">{{ p.code }}</td><td>{{ p.name }} @if (p.status === 'RETIRED') { <span class="tag">Retired</span> }</td>
              <td class="small">{{ lineName(p.line) }}</td><td class="ref small">{{ p.balance_gl_code }}</td>
              <td class="num">@if (p.tier_method !== 'NONE') { <span class="small">{{ p.tier_method === 'BAND' ? 'Bands' : 'Levels' }}: @for (t of p.tiers; track t.from_balance) { {{ rate(t.rate) }}% from {{ fmt(t.from_balance) }}; }</span> } @else { {{ rate(p.interest_rate) }}% }</td><td class="num">{{ fmt(p.min_balance) }}</td>
              <td class="small">{{ p.term_days ? p.term_days + ' days' : p.dormant_after_days ? 'dormant after ' + p.dormant_after_days + ' days' : '' }}</td>
              <td class="small ref">{{ p.charge_codes.join(', ') }}</td><td class="num">{{ p.accounts }}</td>
              <td class="num">@if (canEdit()) { <button class="btn ghost small" type="button" (click)="editProduct(p)">Change</button> }</td></tr>
          } @empty { <tr><td colspan="10" class="empty">No products yet.</td></tr> }
        </tbody>
      </table>
    </div>
    <h2>Charges</h2>
    <div class="table-wrap">
      <table>
        <thead><tr><th>Code</th><th>Name</th><th>When</th><th class="num">Flat</th><th class="num">%</th><th class="num">Min</th><th class="num">Max</th><th>Income GL</th><th></th></tr></thead>
        <tbody>
          @for (c of charges(); track c.id) {
            <tr><td class="ref">{{ c.code }}</td><td>{{ c.name }} @if (!c.active) { <span class="tag">Inactive</span> }</td>
              <td class="small">{{ c.kind === 'MONTHLY' ? 'Month end' : c.event === 'WITHDRAWAL' ? 'Each cash withdrawal' : 'Each transfer out' }}</td>
              <td class="num">{{ fmt(c.flat_amount) }}</td><td class="num">{{ rate(c.percent) }}</td><td class="num">{{ fmt(c.min_amount) }}</td>
              <td class="num">{{ fmt(c.max_amount) }}</td><td class="small"><span class="ref">{{ c.income_gl_code }}</span> {{ c.income_gl_name }}</td>
              <td class="num">@if (canEdit()) { <button class="btn ghost small" type="button" (click)="editCharge(c)">Change</button> }</td></tr>
          } @empty { <tr><td colspan="9" class="empty">No charges yet.</td></tr> }
        </tbody>
      </table>
    </div>
  `,
})
export class ProductsPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly products = signal<Product[]>([]);
  readonly charges = signal<Charge[]>([]);
  readonly glAccounts = signal<GlAccount[]>([]);
  readonly currencies = signal<string[]>(['RWF']);
  readonly pf = signal<ProductForm | null>(null);
  readonly cf = signal<ChargeForm | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly canEdit = computed(() => this.session.can('product.manage', 'charge.manage'));
  readonly activeCharges = computed(() => this.charges().filter((c) => c.active));
  readonly lines = Object.entries(LINES);
  readonly fmt = (v: string | null) => (v ? amount(v) : '');

  ngOnInit(): void {
    this.load();
    this.api.glAccounts().subscribe((g) => this.glAccounts.set(g));
    this.api.currencies().subscribe((c) => this.currencies.set(c.filter((x) => x.active).map((x) => x.code)));
  }

  load(): void {
    this.api.products().subscribe((p) => this.products.set(p));
    this.api.charges().subscribe((c) => this.charges.set(c));
  }

  gls(type: string, systemOnly: boolean, currency?: string): GlAccount[] {
    return this.glAccounts().filter((g) => g.type === type && g.postable && g.active && (!systemOnly || !g.manual_posting)
      && (!currency || g.currency.trim() === currency));
  }

  lineName(l: string): string {
    return LINES[l] ?? l;
  }

  rate(v: string): string {
    return String(Number(v));
  }

  newProduct(): void {
    this.cf.set(null);
    this.pf.set({ code: '', name: '', line: 'SAVINGS', balance_gl_code: '', interest_gl_code: '', interest_rate: '0', capitalise: 'MONTHLY',
      min_balance: '0', min_opening: '0', dormant_after_days: '365', term_days: '', charge_codes: new Set(), status: 'ACTIVE', currency: 'RWF', tier_method: 'NONE', tiers: '' });
  }

  editProduct(p: Product): void {
    this.cf.set(null);
    this.pf.set({ id: p.id, code: p.code, name: p.name, line: p.line, balance_gl_code: p.balance_gl_code, interest_gl_code: p.interest_gl_code ?? '',
      interest_rate: String(Number(p.interest_rate)), capitalise: p.capitalise, min_balance: String(Number(p.min_balance)),
      min_opening: String(Number(p.min_opening)), dormant_after_days: p.dormant_after_days ? String(p.dormant_after_days) : '',
      term_days: p.term_days ? String(p.term_days) : '', charge_codes: new Set(p.charge_codes), status: p.status, currency: p.currency,
      tier_method: p.tier_method ?? 'NONE', tiers: (p.tiers ?? []).map((t) => `${Number(t.from_balance)}:${Number(t.rate)}`).join(', ') });
  }

  lineChanged(f: ProductForm): void {
    f.capitalise = f.line === 'FIXED_DEPOSIT' ? 'AT_MATURITY' : 'MONTHLY';
  }

  toggleCharge(f: ProductForm, code: string): void {
    if (f.charge_codes.has(code)) f.charge_codes.delete(code); else f.charge_codes.add(code);
  }

  newCharge(): void {
    this.pf.set(null);
    this.cf.set({ code: '', name: '', kind: 'TRANSACTION', event: 'TRANSFER_OUT', flat_amount: '0', percent: '0', min_amount: '', max_amount: '',
      income_gl_code: '', active: true });
  }

  editCharge(c: Charge): void {
    this.pf.set(null);
    this.cf.set({ id: c.id, code: c.code, name: c.name, kind: c.kind, event: c.event ?? 'TRANSFER_OUT', flat_amount: String(Number(c.flat_amount)),
      percent: String(Number(c.percent)), min_amount: c.min_amount ? String(Number(c.min_amount)) : '',
      max_amount: c.max_amount ? String(Number(c.max_amount)) : '', income_gl_code: c.income_gl_code, active: c.active });
  }

  saveProduct(f: ProductForm): void {
    const n = (v: string) => (v.trim() === '' ? null : v.trim().replace(/,/g, ''));
    this.run(this.api.saveProduct({
      code: f.code, name: f.name, line: f.line, balance_gl_code: f.balance_gl_code, interest_gl_code: f.interest_gl_code || null,
      interest_rate: n(f.interest_rate) ?? '0', capitalise: f.capitalise, min_balance: n(f.min_balance), min_opening: n(f.min_opening),
      dormant_after_days: f.line === 'FIXED_DEPOSIT' ? null : n(f.dormant_after_days), term_days: f.line === 'FIXED_DEPOSIT' ? n(f.term_days) : null,
      charge_codes: f.line === 'FIXED_DEPOSIT' ? [] : [...f.charge_codes], status: f.status, currency: f.currency,
      tier_method: f.tier_method, tiers: f.tier_method === 'NONE' ? [] : f.tiers.split(',').map((t) => t.trim()).filter((t) => t)
        .map((t) => { const [from, rate] = t.split(':'); return { from_balance: (from ?? '').replace(/[\s,]/g, ''), rate: (rate ?? '').trim() }; }),
    }, f.id), () => this.pf.set(null));
  }

  saveCharge(f: ChargeForm): void {
    const n = (v: string) => (v.trim() === '' ? null : v.trim().replace(/,/g, ''));
    this.run(this.api.saveCharge({
      code: f.code, name: f.name, kind: f.kind, event: f.kind === 'TRANSACTION' ? f.event : null, flat_amount: n(f.flat_amount) ?? '0',
      percent: n(f.percent) ?? '0', min_amount: n(f.min_amount), max_amount: n(f.max_amount), income_gl_code: f.income_gl_code, active: f.active,
    }, f.id), () => this.cf.set(null));
  }

  private run(call: ReturnType<Api['saveProduct']>, done: () => void): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: () => { this.busy.set(false); done(); this.notice.set('Sent for authorisation by another finance officer.'); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
