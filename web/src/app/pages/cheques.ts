import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

/** Cheques drawn on this bank presented here: paid into the payee's account, or returned unpaid. */
@Component({
  selector: 'cb-cheques',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Cheques</h1>
      <p class="muted">On-us cheques: drawn on an account here and paid into another account here. Above the transfer limit a branch manager approves.
        Cheques on other banks go through clearing, which is not connected.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    @if (session.has('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER')) {
      <form class="sheet grid" (ngSubmit)="present()">
        <h2 class="wide">Present a cheque</h2>
        <label>Drawn on account<input name="dr" class="ref" [(ngModel)]="drawer" required placeholder="1000 0000 0012"></label>
        <label>Cheque number<input name="no" class="num" [(ngModel)]="number" inputmode="numeric" required></label>
        <label>Amount (RWF)<input name="amt" class="num" [(ngModel)]="amt" inputmode="decimal" required></label>
        <label>Pay into account<input name="py" class="ref" [(ngModel)]="payee" required></label>
        <label class="wide-2">Narrative<input name="nr" [(ngModel)]="narrative" maxlength="140"></label>
        <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Pay the cheque</button></div>
      </form>
    }
    @if (session.has('BRANCH_MANAGER', 'COMPLIANCE', 'AUDITOR', 'FINANCE', 'CREDIT_MANAGER')) {
      <h2>Returned unpaid (last 30 days)</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>Day</th><th>Cheque</th><th>Drawer</th><th>Account</th><th>Payee account</th><th class="num">Amount</th><th>Why</th></tr></thead>
        <tbody>@for (r of returned(); track r['number']) {
          <tr><td class="nowrap">{{ r['presented_on'] }}</td><td class="ref">{{ r['number'] }}</td><td>{{ r['customer'] }}</td><td class="ref small">{{ r['account_number'] }}</td>
            <td class="ref small">{{ r['payee_account'] }}</td><td class="num">{{ fmt(r['amount']) }}</td><td class="small">{{ why(r['reason']) }}</td></tr>
        } @empty { <tr><td colspan="7" class="muted">None.</td></tr> }</tbody></table></div>
    }
  `,
})
export class ChequesPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly returned = signal<Record<string, unknown>[]>([]);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  drawer = '';
  number = '';
  amt = '';
  payee = '';
  narrative = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    if (this.session.has('BRANCH_MANAGER', 'COMPLIANCE', 'AUDITOR', 'FINANCE', 'CREDIT_MANAGER')) {
      this.api.returnedCheques().subscribe((r) => this.returned.set(r));
    }
  }

  fmt(v: unknown): string {
    return v === null || v === undefined ? '' : amount(String(v));
  }

  why(r: unknown): string {
    return message(String(r ?? '').split(':')[0]);
  }

  present(): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    this.api.presentCheque({ drawer_account_number: this.drawer.replace(/\D/g, ''), cheque_number: Number(this.number.replace(/\D/g, '')),
      amount: this.amt.replace(/[,\s]/g, ''), payee_account_number: this.payee.replace(/\D/g, ''), narrative: this.narrative.trim() || null }).subscribe({
      next: (r) => {
        this.busy.set(false);
        if (r.returned) this.error.set(`Cheque returned unpaid: ${message(r.reason)}`);
        else this.notice.set(r.approval_id ? 'Above the transfer limit: waiting for a branch manager.' : `Cheque paid (${r.ref}).`);
        this.number = '';
        this.amt = '';
        this.load();
      },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
