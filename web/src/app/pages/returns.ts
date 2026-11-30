import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { HttpClient, HttpParams } from '@angular/common/http';
import { amount } from '../core/text';
import { SECTORS } from './loans';

type Tab = 'prudential' | 'loan-classification' | 'large-exposures' | 'deposits' | 'fx-position';
type Row = Record<string, unknown>;

const LABELS: Record<string, string> = {
  core_capital: 'Core capital', total_assets: 'Total assets', risk_weighted_assets: 'Risk-weighted assets', capital_adequacy_ratio: 'Capital adequacy ratio (%)',
  liquid_assets: 'Liquid assets', customer_deposits: 'Customer deposits', liquid_assets_to_deposits: 'Liquid assets to deposits (%)', gross_loans: 'Gross loans',
  provisions: 'Provisions', loans_to_deposits: 'Loans to deposits (%)', npl_ratio: 'Non-performing loans ratio (%)', provision_coverage: 'Provisions to NPLs (%)',
  largest_exposure: 'Largest exposure', largest_exposure_to_capital: 'Largest exposure to core capital (%)', single_obligor_limit: 'Single obligor limit',
};

/** The figures for the returns to BNR: print them or export each table to CSV for BNR's templates. */
@Component({
  selector: 'cb-returns',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>BNR returns</h1>
      <p class="muted">Ledger figures are as at the date chosen; loans, exposures and deposit balances are as they stand now. Fill BNR's templates from these.</p></div>
      <div class="row"><button class="btn ghost" type="button" (click)="print()">Print</button><button class="btn ghost" type="button" (click)="csv()">Export CSV</button></div></div>
    <div class="seg" role="tablist">
      @for (t of tabs; track t[0]) { <button type="button" [class.on]="tab() === t[0]" (click)="show(t[0])">{{ t[1] }}</button> }
    </div>
    <form class="row" (ngSubmit)="load()" style="margin:12px 0"><label>As at<input name="d" type="date" [(ngModel)]="date"></label>
      <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button></form>
    @if (data(); as d) {
      @if (tab() === 'prudential') {
        <section class="sheet"><table><tbody>
          @for (k of keys(d); track k) { <tr><td>{{ label(k) }}</td><td class="num">{{ k.endsWith('ratio') || k.includes('_to_') || k.endsWith('coverage') ? (d[k] ?? '—') : fmt(d[k]) }}</td></tr> }
        </tbody></table>
        <p class="muted small">Capital adequacy is an estimate: core capital over assets weighted by the risk weights set for each GL. Check BNR's current minimums.</p></section>
      }
      @for (t of tables(d); track t.title) {
        <h2>{{ t.title }}</h2>
        <div class="table-wrap"><table>
          <thead><tr>@for (c of t.cols; track c) { <th [class.num]="numeric(t.rows, c)">{{ c.replace('_', ' ').replace('_', ' ') }}</th> }</tr></thead>
          <tbody>@for (r of t.rows; track $index) {
            <tr>@for (c of t.cols; track c) { <td [class.num]="numeric(t.rows, c)">{{ cell(c, r[c]) }}</td> }</tr>
          } @empty { <tr><td [attr.colspan]="t.cols.length" class="muted">Nothing.</td></tr> }</tbody></table></div>
      }
      @for (k of extras(d); track k) { <p class="small">{{ k.replace('_', ' ').replace('_', ' ') }}: <b>{{ fmt(d[k]) }}</b></p> }
    }
  `,
})
export class ReturnsPage implements OnInit {
  private http = inject(HttpClient);
  readonly tabs: [Tab, string][] = [['prudential', 'Prudential ratios'], ['loan-classification', 'Loan classification'],
    ['large-exposures', 'Large exposures'], ['deposits', 'Deposits'], ['fx-position', 'Foreign exchange position']];
  readonly tab = signal<Tab>('prudential');
  readonly data = signal<Row | null>(null);
  date = '';

  ngOnInit(): void {
    this.load();
  }

  show(t: Tab): void {
    this.tab.set(t);
    this.load();
  }

  load(): void {
    this.data.set(null);
    const params = this.date ? new HttpParams().set('date', this.date) : undefined;
    this.http.get<Row>(`/api/returns/${this.tab()}`, { params }).subscribe((d) => this.data.set(d));
  }

  keys(d: Row): string[] {
    return Object.keys(d).filter((k) => k !== 'as_of');
  }

  label(k: string): string {
    return LABELS[k] ?? k;
  }

  tables(d: Row): { title: string; cols: string[]; rows: Row[] }[] {
    const out: { title: string; cols: string[]; rows: Row[] }[] = [];
    for (const [k, v] of Object.entries(d)) {
      if (Array.isArray(v)) {
        const rows = v as Row[];
        const cols = rows.length ? Object.keys(rows[0]).filter((c) => c !== 'id') : [];
        out.push({ title: k.replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase()), cols, rows });
      }
    }
    return out;
  }

  extras(d: Row): string[] {
    if (this.tab() === 'prudential') return [];
    return Object.keys(d).filter((k) => !Array.isArray(d[k]) && k !== 'as_of' && k !== 'note' && typeof d[k] !== 'object');
  }

  numeric(rows: Row[], c: string): boolean {
    return rows.length > 0 && /^-?\d+(\.\d+)?$/.test(String(rows[0][c] ?? '')) && !['code', 'number', 'min_days_past_due'].includes(c);
  }

  cell(c: string, v: unknown): string {
    if (v === null || v === undefined) return '';
    if (c === 'sector') return SECTORS[String(v)] ?? String(v);
    const s = String(v);
    return /^-?\d+\.\d{2}$/.test(s) && !c.includes('percent') ? amount(s) : s;
  }

  fmt(v: unknown): string {
    if (v === null || v === undefined) return '—';
    const s = String(v);
    return /^-?\d+(\.\d+)?$/.test(s) ? amount(s) : s;
  }

  print(): void {
    window.print();
  }

  csv(): void {
    const d = this.data();
    if (!d) return;
    const lines: string[] = [];
    const q = (v: unknown) => `"${String(v ?? '').replace(/"/g, '""')}"`;
    if (this.tab() === 'prudential') {
      for (const k of this.keys(d)) lines.push([q(this.label(k)), q(d[k])].join(','));
    }
    for (const t of this.tables(d)) {
      lines.push(q(t.title));
      lines.push(t.cols.map(q).join(','));
      for (const r of t.rows) lines.push(t.cols.map((c) => q(r[c])).join(','));
      lines.push('');
    }
    const blob = new Blob([lines.join('\n')], { type: 'text/csv' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = `bnr-${this.tab()}-${String(d['as_of'] ?? 'now')}.csv`;
    a.click();
    URL.revokeObjectURL(a.href);
  }
}
