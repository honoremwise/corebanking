import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, TrialBalance, problem } from '../core/api';
import { amount, message } from '../core/text';

@Component({
  selector: 'cb-trial-balance',
  imports: [FormsModule],
  template: `
    <div class="page-head">
      <div><h1>Trial balance</h1><p class="muted">Debits and credits of every postable account up to a business date. Balances are shown on each account's usual side.</p></div>
      <label>As of<input type="date" name="date" [(ngModel)]="date" (change)="load()"></label>
    </div>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    @if (tb(); as t) {
      @for (total of t.totals; track total.currency) {
        <p class="alert" [class.ok]="total.balanced" [class.error]="!total.balanced">
          {{ total.currency }}: debits {{ fmt(total.debit) }}, credits {{ fmt(total.credit) }} · {{ total.balanced ? 'in balance' : 'NOT in balance' }}
        </p>
      }
      <div class="table-wrap">
        <table>
          <thead><tr><th>Code</th><th>Account</th><th class="num">Debits</th><th class="num">Credits</th><th class="num">Balance</th></tr></thead>
          <tbody>
            @for (l of shown(t); track l.code) {
              <tr><td class="ref">{{ l.code }}</td><td>{{ l.name }} <span class="muted small">· {{ l.type.toLowerCase() }}</span></td>
                <td class="num">{{ fmt(l.debit) }}</td><td class="num">{{ fmt(l.credit) }}</td><td class="num"><strong>{{ fmt(l.balance) }}</strong></td></tr>
            }
          </tbody>
        </table>
      </div>
      <label class="check" style="margin-top:10px"><input type="checkbox" name="all" [(ngModel)]="showAll"> Show accounts with no entries</label>
    }
  `,
})
export class TrialBalancePage implements OnInit {
  private api = inject(Api);
  readonly tb = signal<TrialBalance | null>(null);
  readonly error = signal<string | null>(null);
  readonly fmt = amount;
  date = '';
  showAll = false;

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.trialBalance(this.date || undefined).subscribe({
      next: (t) => { this.tb.set(t); this.date = t.as_of; },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  shown(t: TrialBalance) {
    return this.showAll ? t.lines : t.lines.filter((l) => l.debit !== '0.00' || l.credit !== '0.00');
  }
}
