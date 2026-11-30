import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, Currency, RateRow, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

/** Currencies and their rates: finance enters the day's buy, mid and sell; a second finance officer approves. */
@Component({
  selector: 'cb-currencies',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Currencies and rates</h1>
      <p class="muted">RWF for one unit. The bank buys a currency at its buy rate and sells at its sell rate; positions are revalued at mid every close of business.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    <form (ngSubmit)="save()">
      <div class="table-wrap"><table>
        <thead><tr><th>Currency</th><th>In force since</th><th class="num">Buy</th><th class="num">Mid</th><th class="num">Sell</th>
          @if (finance()) { <th class="num">New buy</th><th class="num">New mid</th><th class="num">New sell</th> }<th></th></tr></thead>
        <tbody>@for (c of rows(); track c.code) {
          <tr><td><b>{{ c.code }}</b> <span class="muted small">{{ c.name }}</span></td>
            @if (c.code === 'RWF') { <td colspan="4" class="muted small">Base currency</td> @if (finance()) { <td colspan="3"></td> } }
            @else {
              <td class="nowrap">{{ c.effective_on ?? '—' }}</td><td class="num">{{ c.buy ?? '—' }}</td><td class="num">{{ c.mid ?? '—' }}</td><td class="num">{{ c.sell ?? '—' }}</td>
              @if (finance()) {
                <td class="num"><input class="num" style="width:110px" [name]="'b' + c.code" [(ngModel)]="entry[c.code].buy"></td>
                <td class="num"><input class="num" style="width:110px" [name]="'m' + c.code" [(ngModel)]="entry[c.code].mid"></td>
                <td class="num"><input class="num" style="width:110px" [name]="'s' + c.code" [(ngModel)]="entry[c.code].sell"></td>
              }
              <td><button class="btn ghost small" type="button" (click)="show(c.code)">History</button></td>
            }
          </tr>
        }</tbody>
      </table></div>
      @if (finance()) {
        <div class="row" style="margin-top:12px">
          <label>In force from<input name="eff" type="date" [(ngModel)]="effective"></label>
          <button class="btn" type="submit" style="align-self:flex-end" [disabled]="busy()">Send the filled rows for approval</button>
        </div>
      }
    </form>
    @if (history(); as h) {
      <h2>{{ historyOf() }} rates</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>From</th><th class="num">Buy</th><th class="num">Mid</th><th class="num">Sell</th><th>Entered by</th><th>Approved by</th></tr></thead>
        <tbody>@for (r of h; track $index) {
          <tr><td>{{ r.effective_on }}</td><td class="num">{{ r.buy }}</td><td class="num">{{ r.mid }}</td><td class="num">{{ r.sell }}</td><td>{{ r.entered_by }}</td><td>{{ r.approved_by }}</td></tr>
        } @empty { <tr><td colspan="6" class="muted">No rates yet.</td></tr> }</tbody>
      </table></div>
    }
  `,
})
export class CurrenciesPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly rows = signal<Currency[]>([]);
  readonly history = signal<RateRow[] | null>(null);
  readonly historyOf = signal('');
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly finance = () => this.session.can('fx.rates.enter');
  entry: Record<string, { buy: string; mid: string; sell: string }> = {};
  effective = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.currencies().subscribe({
      next: (r) => {
        for (const c of r) this.entry[c.code] = { buy: '', mid: '', sell: '' };
        this.rows.set(r);
      },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  show(code: string): void {
    this.historyOf.set(code);
    this.api.rateHistory(code).subscribe((h) => this.history.set(h));
  }

  save(): void {
    const rates = Object.entries(this.entry).filter(([, v]) => v.buy && v.mid && v.sell)
      .map(([currency, v]) => ({ currency, buy: v.buy.trim(), mid: v.mid.trim(), sell: v.sell.trim() }));
    if (!rates.length) { this.error.set('Fill in buy, mid and sell for at least one currency.'); return; }
    this.busy.set(true);
    this.error.set(null);
    this.api.newRates({ effective_on: this.effective || null, rates }).subscribe({
      next: () => { this.busy.set(false); this.notice.set('Sent to another finance officer for approval.'); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
