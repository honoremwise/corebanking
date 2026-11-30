import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Api, BankLimits, OverdraftRow, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';
import { accountNumber } from './accounts';

/** Overdrafts in use and over their limit, and the bank's limits (finance changes them with a second officer). */
@Component({
  selector: 'cb-overdrafts',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head"><div><h1>Overdrafts and bank limits</h1>
      <p class="muted">A credit officer asks for an overdraft from the account's page; a credit manager approves. Debit interest accrues daily and is charged at month end.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    <div class="table-wrap"><table>
      <thead><tr><th>Account</th><th>Customer</th><th class="num">Limit</th><th class="num">Rate</th><th>Until</th><th class="num">Drawn</th><th class="num">Over the limit</th><th>Since</th></tr></thead>
      <tbody>@for (o of rows(); track o.id) {
        <tr><td class="ref"><a [routerLink]="['/accounts', o.id]">{{ num(o.number) }}</a></td><td>{{ o.customer }} <span class="muted small">{{ o.customer_number }}</span></td>
          <td class="num">{{ fmt(o.overdraft_limit) }}</td><td class="num">{{ o.overdraft_rate ?? '—' }}%</td><td class="nowrap">{{ o.overdraft_expiry ?? '—' }}</td>
          <td class="num">{{ fmt(o.drawn) }}</td><td class="num">@if (o.excess !== '0.00') { <span class="tag bad">{{ fmt(o.excess) }}</span> }</td><td class="nowrap">{{ o.excess_since ?? '' }}</td></tr>
      } @empty { <tr><td colspan="8" class="muted">No overdrafts.</td></tr> }</tbody>
    </table></div>

    @if (limits(); as l) {
      <section class="sheet" style="margin-top:16px">
        <h2>Bank limits</h2>
        <form class="grid" (ngSubmit)="save(l)">
          <label>Transfers need approval above (RWF)<input name="t" class="num" [(ngModel)]="l.transfer_authorise_above" [disabled]="!session.can('limits.change')"></label>
          <label>Cash needs the head teller above (RWF)<input name="c" class="num" [(ngModel)]="l.cash_authorise_above" [disabled]="!session.can('limits.change')"></label>
          <label>Single obligor limit (RWF)<input name="o" class="num" [(ngModel)]="l.single_obligor_limit" [disabled]="!session.can('limits.change')"></label>
          <label>Withholding tax on interest (%)<input name="w" class="num" [(ngModel)]="l.withholding_tax_percent" [disabled]="!session.can('limits.change')"></label>
          @if (session.can('limits.change')) { <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Ask another finance officer</button></div> }
        </form>
        <p class="muted small">The single obligor limit caps one customer's loans plus overdraft limits. BNR sets it as a share of core capital: keep it up to date.</p>
      </section>
    }
  `,
})
export class OverdraftsPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly rows = signal<OverdraftRow[]>([]);
  readonly limits = signal<BankLimits | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly num = accountNumber;
  readonly fmt = (v: string | null | undefined) => (v ? amount(String(v)) : '');

  ngOnInit(): void {
    this.api.overdrafts().subscribe({ next: (r) => this.rows.set(r), error: (e) => this.error.set(message(problem(e).code)) });
    this.api.bankLimits().subscribe({ next: (l) => this.limits.set({ ...l }) });
  }

  save(l: BankLimits): void {
    const clean = (v: string) => String(v).replace(/[,\s]/g, '');
    this.busy.set(true);
    this.error.set(null);
    this.api.saveBankLimits({ transfer_authorise_above: clean(l.transfer_authorise_above), cash_authorise_above: clean(l.cash_authorise_above),
      single_obligor_limit: clean(l.single_obligor_limit), withholding_tax_percent: clean(l.withholding_tax_percent) }).subscribe({
      next: () => { this.busy.set(false); this.notice.set('Waiting for another finance officer.'); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
