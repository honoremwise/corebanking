import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { Api, Desk, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

const KINDS: Record<string, string> = { VAULT_IN: 'Into the vault', VAULT_OUT: 'Out of the vault', TILL_OPEN: 'Opening cash', TILL_CLOSE: 'Back to the vault',
  DEPOSIT: 'Deposit', WITHDRAWAL: 'Withdrawal', SHORTAGE: 'Shortage', OVERAGE: 'Overage' };

/** The teller's desk: open the till, take deposits, pay withdrawals, count and close. The head teller keeps the vault. */
@Component({
  selector: 'cb-teller',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head"><div><h1>Teller and vault</h1><p class="muted">Cash moves from the vault to tills and back; every movement is a journal entry.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    @if (desk(); as d) {
      <div class="cols">
        @if (isTeller()) {
          <section class="sheet">
            <h2>My till</h2>
            @if (!d.till) {
              <p class="muted small">Your till is closed. Ask for opening cash from the vault; the head teller approves.</p>
              <form class="row" (ngSubmit)="go('till/open', { amount: clean(amt), foreign: foreignOpen() }, 'Waiting for the head teller to approve the opening.')">
                <label>Opening cash (RWF)<input name="oamt" class="num" [(ngModel)]="amt" inputmode="decimal"></label>
                <label>Foreign cash<select name="ocur" [(ngModel)]="openCur"><option value="">None</option>@for (c of currencies; track c) { <option [value]="c">{{ c }}</option> }</select></label>
                @if (openCur) { <label>Amount ({{ openCur }})<input name="ofx" class="num" [(ngModel)]="openFx" inputmode="decimal"></label> }
                <button class="btn" type="submit" style="align-self:flex-end" [disabled]="busy()">Ask to open</button>
              </form>
            } @else {
              <dl class="facts"><dt>Status</dt><dd>{{ d.till.status === 'OPEN' ? 'Open' : d.till.status === 'OPENING' ? 'Waiting for the head teller to open' : 'Waiting for the head teller to close' }}</dd>
                <dt>Cash in the till</dt><dd><b>{{ fmt(d.till.balance) }} RWF</b>@for (f of d.till_foreign; track f.currency) { · <b>{{ fmt(f.balance) }} {{ f.currency }}</b> }</dd></dl>
            }
          </section>
          @if (d.till?.status === 'OPEN') {
            <section class="sheet">
              <h2>Customer cash</h2>
              <form class="grid" (ngSubmit)="cash()">
                <label>Account number<input name="acc" class="ref" [(ngModel)]="account" required placeholder="1000 0000 0012"></label>
                <label>Amount (in the account's currency)<input name="camt" class="num" [(ngModel)]="cashAmt" inputmode="decimal" required></label>
                <label class="wide-2">Narrative<input name="cnarr" [(ngModel)]="narrative" maxlength="200"></label>
                <div class="wide actions">
                  <button class="btn ghost" type="submit" (click)="deposit = false" [disabled]="busy()">Pay withdrawal</button>
                  <button class="btn" type="submit" (click)="deposit = true" [disabled]="busy()">Take deposit</button>
                </div>
              </form>
              <p class="muted small" style="margin:8px 0 0">Cash is in the account's currency (a dollar account takes and pays dollars).
                Above the bank's cash limit (in RWF), the head teller approves first. Withdrawal charges are added.</p>
            </section>
            <section class="sheet">
              <h2>Close the till</h2>
              <form class="row" (ngSubmit)="go('till/close', { counted: clean(counted), foreign_counted: foreignCounted() }, 'Waiting for the head teller to approve the closing.')">
                <label>Cash counted (RWF)<input name="counted" class="num" [(ngModel)]="counted" inputmode="decimal" required></label>
                @for (f of d.till_foreign; track f.currency) {
                  <label>Counted ({{ f.currency }})<input [name]="'cnt' + f.currency" class="num" [(ngModel)]="countedFx[f.currency]" inputmode="decimal" required></label>
                }
                <button class="btn danger" type="submit" style="align-self:flex-end" [disabled]="busy() || !counted">Count and close</button>
              </form>
            </section>
          }
        }
        @if (session.can('teller.vault', 'approve.VAULT_CASH', 'audit.view')) {
          <section class="sheet">
            <h2>Branch vault</h2>
            <dl class="facts"><dt>Cash in the vault</dt><dd><b>{{ fmt(d.vault) }} RWF</b>@for (f of d.vault_foreign; track f.currency) { · <b>{{ fmt(f.balance) }} {{ f.currency }}</b> }</dd></dl>
            @if (session.can('teller.vault')) {
              <form class="row" style="margin-top:12px" (ngSubmit)="go('vault', { direction: direction, amount: clean(vaultAmt), currency: vaultCur }, 'Waiting for the branch manager.')">
                <label>Movement<select name="dir" [(ngModel)]="direction"><option value="IN">In (RWF from the National Bank, other currencies from the nostro)</option>
                  <option value="OUT">Out (back to the National Bank or the nostro)</option></select></label>
                <label>Currency<select name="vcur" [(ngModel)]="vaultCur"><option value="RWF">RWF</option>@for (c of currencies; track c) { <option [value]="c">{{ c }}</option> }</select></label>
                <label>Amount ({{ vaultCur }})<input name="vamt" class="num" [(ngModel)]="vaultAmt" inputmode="decimal" required></label>
                <button class="btn" type="submit" style="align-self:flex-end" [disabled]="busy()">Ask</button>
              </form>
            }
            <h2 style="margin-top:16px">Tills</h2>
            @for (t of d.tills; track t.id) { <p class="small">{{ t.teller }} · {{ t.status }} · {{ fmt(t.balance) }} RWF</p> } @empty { <p class="muted small">No till is open.</p> }
          </section>
        }
      </div>
      @if (d.movements.length) {
        <h2>Today at my till</h2>
        <div class="table-wrap"><table>
          <thead><tr><th>When</th><th>What</th><th>Entry</th><th class="num">Amount</th></tr></thead>
          <tbody>@for (m of d.movements; track $index) {
            <tr><td class="small nowrap">{{ m.created_at.slice(11, 16) }}</td><td>{{ kind(m.kind) }} <span class="muted small">{{ m.narrative }}</span></td>
              <td class="ref small">{{ m.ref }}</td><td class="num">{{ fmt(m.amount) }} {{ m.currency === 'RWF' ? '' : m.currency }}</td></tr>
          }</tbody></table></div>
      }
      <p class="muted small" style="margin-top:12px">Requests wait under <a routerLink="/approvals">Approvals</a>.</p>
    }
  `,
})
export class TellerPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly desk = signal<Desk | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly isTeller = computed(() => this.session.can('teller.till', 'teller.cash'));
  readonly fmt = (v: string | null | undefined) => (v ? amount(v) : '0.00');
  amt = '';
  account = '';
  cashAmt = '';
  narrative = '';
  counted = '';
  vaultAmt = '';
  direction = 'IN';
  deposit = true;
  vaultCur = 'RWF';
  openCur = '';
  openFx = '';
  countedFx: Record<string, string> = {};
  currencies: string[] = [];

  ngOnInit(): void {
    this.load();
    this.api.currencies().subscribe((c) => (this.currencies = c.filter((x) => x.active && x.code !== 'RWF').map((x) => x.code)));
  }

  foreignOpen(): Record<string, string> {
    return this.openCur && this.openFx ? { [this.openCur]: this.clean(this.openFx) } : {};
  }

  foreignCounted(): Record<string, string> {
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(this.countedFx)) out[k] = this.clean(v ?? '');
    return out;
  }

  load(): void {
    this.api.desk().subscribe({ next: (d) => this.desk.set(d), error: (e) => this.error.set(message(problem(e).code)) });
  }

  kind(k: string): string {
    return KINDS[k] ?? k;
  }

  clean(v: string): string {
    return v.replace(/[,\s]/g, '') || '0';
  }

  cash(): void {
    this.run(this.api.teller(this.deposit ? 'deposit' : 'withdrawal', { account_number: this.account.replace(/\D/g, ''), amount: this.clean(this.cashAmt),
      narrative: this.narrative.trim() || null }), (r) => {
      this.cashAmt = '';
      this.narrative = '';
      return r.approval_id ? 'Above the cash limit: waiting for the head teller.' : `${this.deposit ? 'Deposit' : 'Withdrawal'} booked (${r.ref}).`;
    });
  }

  go(action: 'till/open' | 'till/close' | 'vault', body: Record<string, unknown>, done: string): void {
    this.run(this.api.teller(action, body), () => done);
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.notice.set(done(r)); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
