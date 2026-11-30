import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api } from '../core/api';
import { amount } from '../core/text';

interface Line { code: string; name: string; balance?: string; amount?: string }
interface BalanceSheet { as_of: string; assets: Line[]; liabilities: Line[]; equity: Line[]; profit_for_the_period: string; total_assets: string; total_liabilities: string; total_equity: string; balanced: boolean }
interface IncomeStatement { from: string; to: string; income: Line[]; expenses: Line[]; total_income: string; total_expenses: string; profit: string }
interface Rec { code: string; name: string; what: string; gl: string; sub_ledger: string; difference: string; agrees: boolean }

/** Balance sheet, income statement, and the reconciliation of sub-ledgers (accounts, vaults, tills) with the GL. */
interface WhtReport {
  from: string; to: string; rate: string; total_rwf: string;
  rows: { customer: string; customer_number: string; tin: string | null; currency: string; payments: number; gross: string; tax: string; tax_rwf: string }[];
}

@Component({
  selector: 'cb-reports',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Financial reports</h1><p class="muted">From the general ledger, by processing date.</p></div>
      <button class="btn ghost" type="button" (click)="print()">Print</button></div>
    <div class="seg" role="tablist">
      <button type="button" [class.on]="tab() === 'bs'" (click)="tab.set('bs')">Balance sheet</button>
      <button type="button" [class.on]="tab() === 'is'" (click)="tab.set('is')">Income statement</button>
      <button type="button" [class.on]="tab() === 'rec'" (click)="tab.set('rec')">Reconciliation</button>
      <button type="button" [class.on]="tab() === 'wht'" (click)="tab.set('wht'); loadWht()">Withholding tax</button>
    </div>
    @if (tab() === 'bs' && bs(); as b) {
      <form class="row" style="margin-bottom:12px" (ngSubmit)="loadBs()"><label>As at<input type="date" name="asof" [(ngModel)]="asOf"></label>
        <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button>
        <span class="tag" [class.good]="b.balanced" [class.bad]="!b.balanced" style="align-self:center">{{ b.balanced ? 'Balanced' : 'Not balanced' }}</span></form>
      <div class="cols">
        <section class="sheet"><h2>Assets</h2><table><tbody>
          @for (l of b.assets; track l.code) { @if (nonZero(l.balance)) { <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }}</td><td class="num">{{ fmt(l.balance) }}</td></tr> } }
        </tbody><tfoot><tr><td colspan="2">Total assets</td><td class="num">{{ fmt(b.total_assets) }}</td></tr></tfoot></table></section>
        <section class="sheet"><h2>Liabilities and equity</h2><table><tbody>
          @for (l of b.liabilities; track l.code) { @if (nonZero(l.balance)) { <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }}</td><td class="num">{{ fmt(l.balance) }}</td></tr> } }
          <tr class="heading"><td colspan="2">Total liabilities</td><td class="num">{{ fmt(b.total_liabilities) }}</td></tr>
          @for (l of b.equity; track l.code) { @if (nonZero(l.balance)) { <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }}</td><td class="num">{{ fmt(l.balance) }}</td></tr> } }
          <tr><td></td><td>Profit for the period</td><td class="num">{{ fmt(b.profit_for_the_period) }}</td></tr>
        </tbody><tfoot><tr><td colspan="2">Total liabilities and equity</td><td class="num">{{ sum(b.total_liabilities, b.total_equity) }}</td></tr></tfoot></table></section>
      </div>
    }
    @if (tab() === 'is' && is(); as s) {
      <form class="row" style="margin-bottom:12px" (ngSubmit)="loadIs()"><label>From<input type="date" name="f" [(ngModel)]="from"></label>
        <label>To<input type="date" name="t" [(ngModel)]="to"></label><button class="btn ghost" type="submit" style="align-self:flex-end">Show</button></form>
      <section class="sheet"><table><tbody>
        <tr class="heading"><td colspan="3">Income</td></tr>
        @for (l of s.income; track l.code) { <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }}</td><td class="num">{{ fmt(l.amount) }}</td></tr> }
        <tr><td colspan="2"><b>Total income</b></td><td class="num"><b>{{ fmt(s.total_income) }}</b></td></tr>
        <tr class="heading"><td colspan="3">Expenses</td></tr>
        @for (l of s.expenses; track l.code) { <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }}</td><td class="num">{{ fmt(l.amount) }}</td></tr> }
        <tr><td colspan="2"><b>Total expenses</b></td><td class="num"><b>{{ fmt(s.total_expenses) }}</b></td></tr>
      </tbody><tfoot><tr><td colspan="2">Profit ({{ s.from }} to {{ s.to }})</td><td class="num">{{ fmt(s.profit) }}</td></tr></tfoot></table></section>
    }
    @if (tab() === 'rec') {
      <div class="table-wrap"><table>
        <thead><tr><th>GL</th><th>Name</th><th>Against</th><th class="num">GL balance</th><th class="num">Sub-ledger</th><th class="num">Difference</th><th></th></tr></thead>
        <tbody>@for (r of rec(); track r.code) {
          <tr><td class="ref">{{ r.code }}</td><td>{{ r.name }}</td><td class="small">{{ r.what }}</td><td class="num">{{ fmt(r.gl) }}</td>
            <td class="num">{{ fmt(r.sub_ledger) }}</td><td class="num">{{ fmt(r.difference) }}</td>
            <td><span class="tag" [class.good]="r.agrees" [class.bad]="!r.agrees">{{ r.agrees ? 'Agrees' : 'Check' }}</span></td></tr>
        }</tbody></table></div>
      <p class="muted small" style="margin-top:10px">Each GL account behind a product equals the sum of its accounts; cash GLs equal the vaults and open tills.</p>
    }
    @if (tab() === 'wht') {
      <form class="row" (ngSubmit)="loadWht()" style="margin-bottom:12px">
        <label>From<input name="wf" type="date" [(ngModel)]="whtFrom"></label><label>To<input name="wt" type="date" [(ngModel)]="whtTo"></label>
        <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button></form>
      @if (wht(); as w) {
        <p class="small">Tax withheld on interest from {{ w.from }} to {{ w.to }} at {{ w.rate }}%: <b>{{ fmt(w.total_rwf) }} RWF</b> owed to RRA (GL 2410).</p>
        <div class="table-wrap"><table>
          <thead><tr><th>Customer</th><th>TIN</th><th>Currency</th><th class="num">Payments</th><th class="num">Gross interest</th><th class="num">Tax</th><th class="num">Tax (RWF)</th></tr></thead>
          <tbody>@for (r of w.rows; track $index) {
            <tr><td>{{ r.customer }} <span class="muted small">{{ r.customer_number }}</span></td><td>{{ r.tin ?? '' }}</td><td>{{ r.currency }}</td>
              <td class="num">{{ r.payments }}</td><td class="num">{{ fmt(r.gross) }}</td><td class="num">{{ fmt(r.tax) }}</td><td class="num">{{ fmt(r.tax_rwf) }}</td></tr>
          } @empty { <tr><td colspan="7" class="muted">Nothing withheld in this period.</td></tr> }</tbody></table></div>
      }
    }
  `,
})
export class ReportsPage implements OnInit {
  private api = inject(Api);
  readonly tab = signal<'bs' | 'is' | 'rec' | 'wht'>('bs');
  readonly wht = signal<WhtReport | null>(null);
  whtFrom = '';
  whtTo = '';
  readonly bs = signal<BalanceSheet | null>(null);
  readonly is = signal<IncomeStatement | null>(null);
  readonly rec = signal<Rec[]>([]);
  asOf = '';
  from = '';
  to = '';

  ngOnInit(): void {
    this.loadBs();
    this.loadIs();
    this.api.report<Rec[]>('reconciliation').subscribe((r) => this.rec.set(r));
  }

  loadBs(): void {
    this.api.report<BalanceSheet>('balance-sheet', { date: this.asOf || undefined }).subscribe((b) => this.bs.set(b));
  }

  loadIs(): void {
    this.api.report<IncomeStatement>('income-statement', { from: this.from || undefined, to: this.to || undefined }).subscribe((s) => this.is.set(s));
  }

  loadWht(): void {
    this.api.report<WhtReport>('withholding-tax', { from: this.whtFrom || undefined, to: this.whtTo || undefined }).subscribe((w) => this.wht.set(w));
  }

  fmt(v: string | number | null | undefined): string {
    return v === null || v === undefined ? '' : amount(String(v));
  }

  nonZero(v: string | undefined): boolean {
    return Number(v ?? 0) !== 0;
  }

  sum(a: string, b: string): string {
    return amount((Number(a) + Number(b)).toFixed(2));
  }

  print(): void {
    window.print();
  }
}
