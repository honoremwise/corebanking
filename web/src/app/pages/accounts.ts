import { Component, OnInit, computed, inject, input, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { Account, AccountRow, Api, ChequeInfo, FxQuote, Product, StandingOrder, Statement, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

const STATUS: Record<string, string> = { PENDING: 'Waiting for approval', ACTIVE: 'Active', DORMANT: 'Dormant', CLOSED: 'Closed', REJECTED: 'Rejected' };
const RESTRICTIONS: Record<string, string> = { NONE: 'None', NO_DEBITS: 'No debits', NO_CREDITS: 'No credits', ALL: 'No movements' };

/** 100000000012 -> "1000 0000 0012". */
export function accountNumber(n: string | null | undefined): string {
  return n && n.length === 12 ? `${n.slice(0, 4)} ${n.slice(4, 8)} ${n.slice(8)}` : n ?? '';
}

@Component({
  selector: 'cb-accounts',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Accounts</h1><p class="muted">Current, savings and fixed-deposit accounts. Open one from the customer's record.</p></div>
    </div>
    <section class="sheet">
      <form class="row" (ngSubmit)="load()">
        <label style="flex:1">Search<input name="q" [(ngModel)]="q" placeholder="Account number, title, customer name or number"></label>
        <button class="btn" type="submit" style="align-self:flex-end">Search</button>
      </form>
    </section>
    <div class="table-wrap">
      <table>
        <thead><tr><th>Account</th><th>Title</th><th>Product</th><th>Customer</th><th>Status</th><th class="num">Balance (RWF)</th></tr></thead>
        <tbody>
          @for (a of rows(); track a.id) {
            <tr class="link" (click)="go(a)"><td class="ref nowrap"><a [routerLink]="['/accounts', a.id]" (click)="$event.stopPropagation()">{{ num(a.number) }}</a></td>
              <td>{{ a.title }}</td><td class="small">{{ a.product_name }}</td><td class="small">{{ a.customer_name }} <span class="muted ref">{{ a.customer_number }}</span></td>
              <td><span class="tag" [class.good]="a.status === 'ACTIVE'" [class.warn]="a.status === 'PENDING' || a.status === 'DORMANT'">{{ status(a.status) }}</span>
                @if (a.restriction !== 'NONE') { <span class="tag bad">{{ restriction(a.restriction) }}</span> }</td>
              <td class="num">{{ fmt(a.balance) }}</td></tr>
          } @empty { <tr><td colspan="6" class="empty">No accounts found.</td></tr> }
        </tbody>
      </table>
    </div>
  `,
})
export class AccountsPage implements OnInit {
  private api = inject(Api);
  private router = inject(Router);
  readonly rows = signal<AccountRow[]>([]);
  readonly num = accountNumber;
  readonly fmt = amount;
  q = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.accounts({ q: this.q.trim() }).subscribe((r) => this.rows.set(r));
  }

  go(a: AccountRow): void {
    this.router.navigate(['/accounts', a.id]);
  }

  status(s: string): string {
    return STATUS[s] ?? s;
  }

  restriction(r: string): string {
    return RESTRICTIONS[r] ?? r;
  }
}

// ---------------------------------------------------------------------------------------------------------------

@Component({
  selector: 'cb-open-account',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Open an account</h1><p class="muted">For an active customer. A branch manager approves (compliance, for a high-risk customer).</p></div>
      <a class="btn ghost" [routerLink]="['/customers', customer()]">Back to the customer</a>
    </div>
    @if (done(); as d) {
      <section class="sheet"><p class="alert ok">Account <b class="ref">{{ num(d.number) }}</b> saved. It is active once approved.</p>
        <a class="btn" [routerLink]="['/accounts', d.id]">Open the account</a></section>
    } @else {
      <form class="sheet" (ngSubmit)="save()">
        <div class="grid">
          <label>Product<select name="product" [(ngModel)]="productCode" required>
            <option value="">Choose…</option>
            @for (p of products(); track p.id) { <option [value]="p.code">{{ p.name }} ({{ p.code }}) · {{ rate(p.interest_rate) }}%{{ p.term_days ? ' · ' + p.term_days + ' days' : '' }}</option> }
          </select></label>
          <label class="wide-2">Title<input name="title" [(ngModel)]="title" maxlength="200" placeholder="The customer's name if left empty"></label>
          @if (chosen()?.line === 'FIXED_DEPOSIT') {
            <label>Amount (RWF)<input name="amount" class="num" [(ngModel)]="amountIn" inputmode="decimal" required></label>
            <label>Funded from<select name="funding" [(ngModel)]="funding" required><option value="">Choose…</option>
              @for (a of own(); track a.id) { <option [value]="a.id">{{ num(a.number) }} · {{ a.product_name }} · {{ fmt(a.balance) }}</option> }</select></label>
            <label>At maturity<select name="instruction" [(ngModel)]="instruction"><option value="PAY_OUT">Pay out</option><option value="ROLL_OVER">Roll over</option></select></label>
            <label>Pay out to<select name="payout" [(ngModel)]="payout"><option value="">The funding account</option>
              @for (a of own(); track a.id) { <option [value]="a.id">{{ num(a.number) }} · {{ a.product_name }}</option> }</select></label>
            <p class="wide muted small">Minimum {{ fmt(chosen()!.min_opening) }} RWF. The money moves from the funding account when the deposit is approved; the rate and the maturity date are fixed then.</p>
          }
        </div>
        @if (error()) { <p class="alert error" style="margin-top:12px">{{ error() }}</p> }
        <div class="actions"><button class="btn" type="submit" [disabled]="busy() || !productCode">Send for approval</button></div>
      </form>
    }
  `,
})
export class OpenAccountPage implements OnInit {
  private api = inject(Api);
  readonly customer = input.required<string>();
  readonly products = signal<Product[]>([]);
  readonly own = signal<AccountRow[]>([]);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly done = signal<{ id: string; number: string } | null>(null);
  readonly num = accountNumber;
  readonly fmt = amount;
  productCode = '';
  title = '';
  amountIn = '';
  funding = '';
  instruction = 'PAY_OUT';
  payout = '';

  readonly chosen = () => this.products().find((p) => p.code === this.productCode) ?? null;

  ngOnInit(): void {
    this.api.products().subscribe((p) => this.products.set(p.filter((x) => x.status === 'ACTIVE')));
    this.api.accounts({ customer: this.customer() }).subscribe((a) => this.own.set(a.filter((x) => x.status === 'ACTIVE' && x.line !== 'FIXED_DEPOSIT')));
  }

  rate(v: string): string {
    return String(Number(v));
  }

  save(): void {
    const deposit = this.chosen()?.line === 'FIXED_DEPOSIT';
    this.busy.set(true);
    this.error.set(null);
    this.api.openAccount({
      customer_id: this.customer(), product_code: this.productCode, title: this.title.trim() || null,
      amount: deposit ? this.amountIn.replace(/[,\s]/g, '') : null, funding_account_id: deposit ? this.funding || null : null,
      maturity_instruction: deposit ? this.instruction : null, payout_account_id: deposit ? this.payout || null : null,
    }).subscribe({
      next: (r) => { this.busy.set(false); this.done.set(r); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}

// ---------------------------------------------------------------------------------------------------------------

type Panel = 'transfer' | 'hold' | 'restriction' | 'close' | 'reactivate' | 'order' | 'exchange' | null;

@Component({
  selector: 'cb-account',
  imports: [FormsModule, RouterLink],
  template: `
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (acct(); as a) {
      <div class="page-head">
        <div>
          <p class="muted small" style="margin:0"><a routerLink="/accounts">Accounts</a> / <a [routerLink]="['/customers', a.customer_id]">{{ a.customer_name }}</a></p>
          <h1><span class="ref" style="font-size:22px">{{ num(a.number) }}</span> · {{ a.title }}</h1>
          <div class="row">
            <span class="tag" [class.good]="a.status === 'ACTIVE'" [class.warn]="a.status === 'PENDING' || a.status === 'DORMANT'" [class.bad]="a.status === 'REJECTED'">{{ status(a.status) }}</span>
            @if (a.restriction !== 'NONE') { <span class="tag bad">{{ restriction(a.restriction) }}: {{ a.restriction_reason }}</span> }
            <span class="muted small">{{ a.product_name }} · {{ a.branch_code }}</span>
          </div>
        </div>
      </div>

      <div class="cols">
        <section class="sheet">
          <h2>Balance</h2>
          <dl class="facts">
            <dt>Balance</dt><dd class="num" style="text-align:left"><b>{{ fmt(a.balance) }} {{ a.currency }}</b></dd>
            <dt>Available</dt><dd class="num" style="text-align:left">{{ fmt(a.available) }}</dd>
            <dt>Interest so far</dt><dd class="num" style="text-align:left">{{ accrued(a.accrued_interest) }} at {{ rate(a.interest_rate) }}% a year</dd>
            @if (a.line !== 'FIXED_DEPOSIT') { <dt>Minimum balance</dt><dd>{{ fmt(a.min_balance) }}</dd> }
            @if (a.overdraft_limit !== '0.00' || a.excess_since) {
              <dt>Overdraft</dt><dd>{{ fmt(a.overdraft_limit) }} at {{ a.overdraft_rate }}% until {{ a.overdraft_expiry || '—' }}</dd>
              <dt>Debit interest so far</dt><dd>{{ fmt(a.accrued_debit_interest) }}</dd>
              @if (a.excess_since) { <dt>Over the limit since</dt><dd><span class="tag bad">{{ a.excess_since }}</span></dd> }
            }
          </dl>
        </section>
        <section class="sheet">
          <h2>{{ a.line === 'FIXED_DEPOSIT' ? 'Deposit' : 'Account' }}</h2>
          <dl class="facts">
            <dt>Opened</dt><dd>{{ a.opened_on || '—' }}</dd>
            @if (a.line === 'FIXED_DEPOSIT') {
              <dt>Principal</dt><dd>{{ fmt(a.principal) }}</dd><dt>Matures</dt><dd>{{ a.maturity_date }}</dd>
              <dt>At maturity</dt><dd>{{ a.maturity_instruction === 'ROLL_OVER' ? 'Roll over' : 'Pay out to ' + num(a.payout_account) }}</dd>
            } @else {
              <dt>Last activity</dt><dd>{{ a.last_activity_on || '—' }}</dd>
            }
            @if (a.closed_on) { <dt>Closed</dt><dd>{{ a.closed_on }}</dd> }
          </dl>
        </section>
      </div>

      @if (canAct() && (a.status === 'ACTIVE' || a.status === 'DORMANT')) {
        <div class="row" style="margin-bottom:12px">
          @if (a.line !== 'FIXED_DEPOSIT' && a.status === 'ACTIVE') { <button class="btn" type="button" (click)="open('transfer')">Transfer</button>
            <button class="btn ghost" type="button" (click)="open('exchange')">Currency exchange</button> }
          @if (canService()) {
            <button class="btn ghost" type="button" (click)="open('hold')">Place a hold</button>
            <button class="btn ghost" type="button" (click)="open('restriction')">Posting restriction</button>
            @if (a.line !== 'FIXED_DEPOSIT' && a.status === 'ACTIVE') { <button class="btn ghost" type="button" (click)="open('order')">Standing order</button> }
            @if (a.status === 'DORMANT') { <button class="btn ghost" type="button" (click)="open('reactivate')">Reactivate</button> }
            @if (a.line !== 'FIXED_DEPOSIT') { <button class="btn ghost" type="button" (click)="open('close')">Close the account</button> }
          }
        </div>
      }
      @if (session.can('overdraft.request') && a.line === 'CURRENT' && a.status === 'ACTIVE') {
        <form class="sheet grid" (ngSubmit)="overdraft()">
          <h2 class="wide">Overdraft</h2>
          <label>Limit (RWF, 0 cancels)<input name="odl" class="num" [(ngModel)]="odLimit" inputmode="decimal" required></label>
          <label>Rate (% a year)<input name="odr" class="num" [(ngModel)]="odRate" inputmode="decimal"></label>
          <label>Until<input name="ode" type="date" [(ngModel)]="odExpiry"></label>
          <label class="wide-2">Reason<input name="odw" [(ngModel)]="odReason" maxlength="200"></label>
          <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Ask a credit manager</button></div>
        </form>
      }

      @if (panel() === 'transfer') {
        <form class="sheet grid" (ngSubmit)="transfer()">
          <label>To account number<input name="to" class="ref" [(ngModel)]="to" placeholder="1000 0000 0012" required></label>
          <label>Amount (RWF)<input name="amt" class="num" [(ngModel)]="amt" inputmode="decimal" required></label>
          <label class="wide-2">Narrative<input name="narr" [(ngModel)]="narrative" maxlength="200"></label>
          <p class="wide muted small">Above the bank's limit, a branch manager approves before it moves. Transfer charges are added.</p>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Transfer</button></div>
        </form>
      }
      @if (panel() === 'hold') {
        <form class="sheet grid" (ngSubmit)="hold()">
          <label>Amount (RWF)<input name="hamt" class="num" [(ngModel)]="amt" inputmode="decimal" required></label>
          <label class="wide-2">Reason<input name="hreason" [(ngModel)]="reason" maxlength="200" required placeholder="e.g. court order 12/2026"></label>
          <label>Until (optional)<input name="huntil" type="date" [(ngModel)]="until"></label>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Place the hold</button></div>
        </form>
      }
      @if (panel() === 'restriction') {
        <form class="sheet grid" (ngSubmit)="restrict()">
          <label>Restriction<select name="rr" [(ngModel)]="restrictionIn">@for (r of restrictions; track r[0]) { <option [value]="r[0]">{{ r[1] }}</option> }</select></label>
          <label class="wide-2">Reason<input name="rreason" [(ngModel)]="reason" maxlength="200" required></label>
          <p class="wide muted small">Compliance approves every change of restriction.</p>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Send for approval</button></div>
        </form>
      }
      @if (panel() === 'reactivate') {
        <form class="sheet grid" (ngSubmit)="act('reactivate', { reason: reason })">
          <label class="wide">Reason<input name="areason" [(ngModel)]="reason" maxlength="200" placeholder="e.g. customer came in with their ID"></label>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Send for approval</button></div>
        </form>
      }
      @if (panel() === 'close') {
        <form class="sheet grid" (ngSubmit)="act('close', { transfer_to: closeTo || null, reason: reason })">
          <label>Move the balance to<select name="closeto" [(ngModel)]="closeTo"><option value="">(the balance is zero)</option>
            @for (o of others(); track o.id) { <option [value]="o.id">{{ num(o.number) }} · {{ o.product_name }}</option> }</select></label>
          <label class="wide-2">Reason<input name="creason" [(ngModel)]="reason" maxlength="200"></label>
          <p class="wide muted small">Interest so far is paid in first. A branch manager approves.</p>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn danger" type="submit" [disabled]="busy()">Send for approval</button></div>
        </form>
      }

      @if (panel() === 'exchange') {
        <form class="sheet grid" (ngSubmit)="exchange()">
          <label>To account (another currency)<select name="fxto" [(ngModel)]="fxTo" required><option value="">Choose…</option>
            @for (o of others(); track o.id) { @if (o.currency !== a.currency) { <option [value]="o.id">{{ num(o.number) }} · {{ o.currency }} · {{ o.product_name }}</option> } }</select></label>
          <label>Amount ({{ a.currency }})<input name="fxamt" class="num" [(ngModel)]="fxAmt" inputmode="decimal" required></label>
          <div class="wide row"><button class="btn ghost" type="button" (click)="quote()" [disabled]="!fxTo || !fxAmt">Show the rate</button>
            @if (fxQuote(); as q) { <span class="small">{{ fmt(q.amount) }} {{ q.from_currency }} → <b>{{ fmt(q.credited) }} {{ q.to_currency }}</b> at {{ q.rate }}</span> }</div>
          <p class="wide muted small">The bank buys at its buy rate and sells at its sell rate. Above the transfer limit, a branch manager approves.</p>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Exchange</button></div>
        </form>
      }
      @if (panel() === 'order') {
        <form class="sheet grid" (ngSubmit)="newOrder()">
          <label>To account number<input name="soto" class="ref" [(ngModel)]="soTo" required placeholder="1000 0000 0012"></label>
          <label>Amount (RWF)<input name="soamt" class="num" [(ngModel)]="soAmt" inputmode="decimal" required></label>
          <label>Every<select name="sofreq" [(ngModel)]="soFreq"><option value="WEEKLY">Week</option><option value="MONTHLY">Month</option>
            <option value="QUARTERLY">Quarter</option><option value="YEARLY">Year</option></select></label>
          <label>First payment<input name="sostart" type="date" [(ngModel)]="soStart" required></label>
          <label>Last payment (optional)<input name="soend" type="date" [(ngModel)]="soEnd"></label>
          <label>Narrative<input name="sonarr" [(ngModel)]="soNarr" maxlength="140"></label>
          <p class="wide muted small">Paid at close of business on (or after) each date, with transfer charges. If funds are short it is tried for three days. A branch manager approves.</p>
          <div class="wide actions"><button class="btn ghost" type="button" (click)="panel.set(null)">Cancel</button><button class="btn" type="submit" [disabled]="busy()">Send for approval</button></div>
        </form>
      }
      @if (orders().length) {
        <h2>Standing orders</h2>
        <div class="table-wrap" style="margin-bottom:16px"><table>
          <thead><tr><th>From</th><th>To</th><th class="num">Amount</th><th>Every</th><th>Next</th><th>Status</th><th>Last attempt</th><th></th></tr></thead>
          <tbody>@for (o of orders(); track o.id) {
            <tr><td class="ref small">{{ num(o.from_number) }}</td><td class="ref small">{{ num(o.to_number) }} <span class="muted">{{ o.beneficiary }}</span></td>
              <td class="num">{{ fmt(o.amount) }}</td><td>{{ o.frequency.toLowerCase() }}</td><td class="nowrap">{{ o.next_date }}</td>
              <td>{{ o.status }}@if (o.failed_since) { <span class="tag bad">short since {{ o.failed_since }}</span> }</td>
              <td class="small">{{ o.last_outcome === 'PAID' ? 'Paid' : (o.last_outcome ?? '') }}</td>
              <td>@if (canService() && o.status === 'ACTIVE') { <button class="btn ghost small" type="button" (click)="cancelOrder(o.id)">Cancel</button> }</td></tr>
          }</tbody></table></div>
      }

      @if (a.line === 'CURRENT') {
        <h2>Cheques</h2>
        <div class="row" style="margin-bottom:8px">
          @if (canService() && a.status === 'ACTIVE') {
            <button class="btn ghost small" type="button" (click)="issueBook()">Issue a book of 25</button>
            <button class="btn ghost small" type="button" (click)="stopCheque()">Stop a cheque</button>
            <button class="btn ghost small" type="button" (click)="liftCheque()">Lift a stop</button>
          }
          @for (b of chequeInfo()?.books ?? []; track b.id) { <span class="small muted">Book {{ b.first_number }}–{{ b.last_number }} ({{ b.unused }} unused)</span> }
        </div>
        @if (chequeInfo()?.cheques?.length) {
          <div class="table-wrap" style="margin-bottom:16px"><table>
            <thead><tr><th>Cheque</th><th>Status</th><th>Day</th><th class="num">Amount</th><th>Paid into</th><th>Entry</th><th>Note</th></tr></thead>
            <tbody>@for (q of chequeInfo()!.cheques; track q.number) {
              <tr><td class="ref">{{ q.number }}</td><td>{{ q.status }}</td><td class="nowrap">{{ q.presented_on ?? '' }}</td><td class="num">{{ fmt(q.amount) }}</td>
                <td class="ref small">{{ num(q.payee_account) }}</td><td class="ref small">{{ q.ref ?? '' }}</td><td class="small">{{ q.reason ?? '' }}</td></tr>
            }</tbody></table></div>
        }
      }

      @if (a.holds.length) {
        <h2>Holds</h2>
        <div class="table-wrap" style="margin-bottom:16px"><table>
          <thead><tr><th class="num">Amount</th><th>Reason</th><th>Until</th><th>Placed by</th><th>Status</th><th></th></tr></thead>
          <tbody>@for (h of a.holds; track h.id) {
            <tr><td class="num">{{ fmt(h.amount) }}</td><td>{{ h.reason }}</td><td>{{ h.until_date || '—' }}</td><td class="small">{{ h.placed_by }}</td>
              <td><span class="tag" [class.warn]="h.status === 'ACTIVE'">{{ h.status === 'ACTIVE' ? 'Active' : 'Released' }}</span></td>
              <td class="num">@if (h.status === 'ACTIVE' && canService()) { <button class="btn ghost small" type="button" (click)="release(h.id)">Release…</button> }</td></tr>
          }</tbody></table></div>
      }

      <h2>Statement</h2>
      <form class="row" style="margin-bottom:12px" (ngSubmit)="loadStatement()">
        <label>From<input type="date" name="from" [(ngModel)]="from"></label>
        <label>To<input type="date" name="tod" [(ngModel)]="toDate"></label>
        <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button>
        <button class="btn ghost" type="button" style="align-self:flex-end" (click)="print()">Print</button>
      </form>
      @if (st(); as s) {
        <div class="table-wrap">
          <table>
            <thead><tr><th>Date</th><th>Value</th><th>Code</th><th>Narrative</th><th class="num">Debit</th><th class="num">Credit</th><th class="num">Balance</th><th></th></tr></thead>
            <tbody>
              <tr class="heading"><td colspan="6">Opening balance {{ s.from }}</td><td class="num">{{ fmt(s.opening_balance) }}</td><td></td></tr>
              @for (e of s.entries; track $index) {
                <tr><td class="nowrap">{{ e.business_date }}</td><td class="nowrap small">{{ e.value_date }}</td><td class="ref" [title]="e.code_name">{{ e.code }}</td>
                  <td>{{ e.narrative }} <span class="muted ref small">{{ e.ref }}</span></td>
                  <td class="num">{{ nz(e.debit) }}</td><td class="num">{{ nz(e.credit) }}</td><td class="num">{{ fmt(e.balance_after) }}</td>
                  <td class="num">@if (canService() && e.code !== 'REV') { <button class="btn ghost small" type="button" (click)="reverse(e.ref)">Reverse…</button> }</td></tr>
              } @empty { <tr><td colspan="8" class="empty">No movements in this period.</td></tr> }
              <tr class="heading"><td colspan="6">Closing balance {{ s.to }}</td><td class="num">{{ fmt(s.closing_balance) }}</td><td></td></tr>
            </tbody>
          </table>
        </div>
      }
    }
  `,
})
export class AccountPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly id = input.required<string>();
  readonly acct = signal<Account | null>(null);
  readonly st = signal<Statement | null>(null);
  readonly others = signal<AccountRow[]>([]);
  readonly orders = signal<StandingOrder[]>([]);
  readonly fxQuote = signal<FxQuote | null>(null);
  readonly chequeInfo = signal<ChequeInfo | null>(null);
  readonly panel = signal<Panel>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly canAct = computed(() => this.session.can('account.transfer', 'account.hold.place', 'account.restrict', 'account.close', 'fx.exchange'));
  readonly canService = computed(() => this.session.can('account.close', 'account.reverse', 'standing_order.create', 'cheque.book.issue'));
  readonly restrictions = Object.entries(RESTRICTIONS);
  readonly num = accountNumber;
  readonly fmt = (v: string | null) => (v ? amount(v) : '');
  to = '';
  amt = '';
  narrative = '';
  reason = '';
  until = '';
  restrictionIn = 'NO_DEBITS';
  closeTo = '';
  fxTo = '';
  fxAmt = '';
  soTo = '';
  soAmt = '';
  soFreq = 'MONTHLY';
  soStart = '';
  soEnd = '';
  soNarr = '';
  odLimit = '';
  odRate = '18';
  odExpiry = '';
  odReason = '';
  from = '';
  toDate = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.account(this.id()).subscribe({
      next: (a) => {
        this.acct.set(a);
        this.api.standingOrders(a.id).subscribe((o) => this.orders.set(o));
        if (a.line === 'CURRENT') this.api.cheques(a.id).subscribe((c) => this.chequeInfo.set(c));
        this.api.accounts({ customer: a.customer_id }).subscribe((o) => this.others.set(o.filter((x) => x.id !== a.id && x.status === 'ACTIVE' && x.line !== 'FIXED_DEPOSIT')));
      },
      error: (e) => this.error.set(message(problem(e).code)),
    });
    this.loadStatement();
  }

  loadStatement(): void {
    this.api.statement(this.id(), this.from || undefined, this.toDate || undefined).subscribe({ next: (s) => this.st.set(s), error: () => undefined });
  }

  status(s: string): string {
    return STATUS[s] ?? s;
  }

  restriction(r: string): string {
    return RESTRICTIONS[r] ?? r;
  }

  rate(v: string): string {
    return String(Number(v));
  }

  accrued(v: string): string {
    return amount((Math.floor(Number(v) * 100) / 100).toFixed(2));
  }

  nz(v: string): string {
    return Number(v) ? amount(v) : '';
  }

  open(p: Panel): void {
    this.panel.set(p);
    this.reason = '';
    this.amt = '';
    this.error.set(null);
  }

  print(): void {
    window.print();
  }

  transfer(): void {
    this.run(this.api.transfer({ from_account_id: this.id(), to_account_number: this.to.replace(/\D/g, ''), amount: this.amt.replace(/[,\s]/g, ''),
      narrative: this.narrative.trim() || null }), (r) => (r.approval_id ? 'Above the limit: waiting for a branch manager under Approvals.' : `Transferred (${r.ref}).`));
  }

  hold(): void {
    this.run(this.api.accountAction(this.id(), 'holds', { amount: this.amt.replace(/[,\s]/g, ''), reason: this.reason.trim(), until_date: this.until || null }),
      () => 'Hold placed.');
  }

  restrict(): void {
    this.run(this.api.accountAction(this.id(), 'restriction', { restriction: this.restrictionIn, reason: this.reason.trim() }), () => 'Sent to compliance for approval.');
  }

  act(action: 'reactivate' | 'close', body: Record<string, unknown>): void {
    this.run(this.api.accountAction(this.id(), action, body), () => 'Sent for approval.');
  }

  issueBook(): void {
    this.run(this.api.issueChequeBook(this.id(), 25), (r) => `Cheque book issued: ${r.first_number} to ${r.last_number}.`);
  }

  stopCheque(): void {
    const range = prompt('Cheque number to stop (or a range, e.g. 100010-100012)?');
    if (!range) return;
    const [from, to] = range.split('-').map((x) => Number(x.replace(/\D/g, '')));
    const reason = prompt('Why (lost, stolen, disputed)?');
    if (!reason || !reason.trim()) return;
    this.run(this.api.stopCheques(this.id(), from, to || null, reason.trim()), (r) => `${r.stopped} cheque(s) stopped.`);
  }

  liftCheque(): void {
    const n = Number((prompt('Cheque number whose stop is lifted?') ?? '').replace(/\D/g, ''));
    const reason = n ? prompt('Why lift the stop?') : null;
    if (!n || !reason || !reason.trim()) return;
    this.run(this.api.liftStop(this.id(), n, reason.trim()), () => 'Sent to a branch manager for approval.');
  }

  quote(): void {
    this.api.fxQuote(this.id(), this.fxTo, this.fxAmt.replace(/[,\s]/g, '')).subscribe({
      next: (q) => this.fxQuote.set(q), error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  exchange(): void {
    this.run(this.api.exchange({ from_account_id: this.id(), to_account_id: this.fxTo, amount: this.fxAmt.replace(/[,\s]/g, '') }), (r) => {
      this.fxAmt = '';
      this.fxQuote.set(null);
      return r.approval_id ? 'Above the transfer limit: waiting for a branch manager.' : `Exchanged (${r.ref}): ${r.credited} credited at ${r.rate}.`;
    });
  }

  newOrder(): void {
    this.run(this.api.newStandingOrder({ from_account_id: this.id(), to_account_number: this.soTo.replace(/\D/g, ''),
      amount: this.soAmt.replace(/[,\s]/g, ''), frequency: this.soFreq, start_date: this.soStart || null, end_date: this.soEnd || null,
      narrative: this.soNarr.trim() || null }), () => 'Standing order sent to a branch manager for approval.');
  }

  cancelOrder(id: string): void {
    if (confirm('Cancel this standing order?')) {
      this.run(this.api.cancelStandingOrder(id), () => 'Standing order cancelled.');
    }
  }

  overdraft(): void {
    this.run(this.api.requestOverdraft(this.id(), { limit: this.odLimit.replace(/[,\s]/g, ''), rate: this.odRate || null,
      expiry: this.odExpiry || null, reason: this.odReason.trim() || null }), () => 'Sent to a credit manager for approval.');
  }

  release(hold: string): void {
    this.run(this.api.releaseHold(hold), () => 'Release sent to a branch manager for approval.');
  }

  reverse(ref: string): void {
    const reason = prompt('Why reverse ' + ref + '?');
    if (reason && reason.trim()) {
      this.run(this.api.reverseEntry(ref, reason.trim()), () => 'Reversal sent to a branch manager for approval.');
    }
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.panel.set(null); this.notice.set(done(r)); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
