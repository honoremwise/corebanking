import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Api, Approval, FieldChange, problem } from '../core/api';
import { FIELD_NAMES, amount, message } from '../core/text';

interface StoredLine { gl_code: string; debit: string | null; credit: string | null; narrative: string | null }

/** Maker-checker: requests from others, to approve or reject with a reason; your own, to withdraw. */
@Component({
  selector: 'cb-approvals',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Approvals</h1><p class="muted">A second person approves manual journals, reversals, customers and their changes, the calendar, and close of business ahead of the system date.</p></div>
      <select [(ngModel)]="status" (ngModelChange)="load()" aria-label="Show">
        <option value="PENDING">Waiting</option><option value="APPROVED">Approved</option>
        <option value="REJECTED">Rejected</option><option value="CANCELLED">Withdrawn</option><option value="">All</option>
      </select>
    </div>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    @for (a of list(); track a.id) {
      <section class="sheet">
        <div class="page-head" style="margin-bottom:8px">
          <div>
            <h2 style="margin:0">{{ a.summary }}</h2>
            <p class="muted small">{{ kindName(a.kind) }} · asked by {{ a.maker_name }} · {{ a.created_at.slice(0, 16).replace('T', ' ') }}</p>
            @if (a.steps.length) {
              <p class="small" style="margin:4px 0 0">@for (s of a.steps; track $index; let i = $index) {
                @if (i) { → }
                @if (a.decisions[i]) { <span class="tag good">{{ s }}: {{ a.decisions[i].checker_name }}</span> }
                @else if (i === a.steps.length - 1 && a.status === 'APPROVED') { <span class="tag good">{{ s }}: {{ a.checker_name }}</span> }
                @else if (i === a.level && a.status === 'PENDING') { <span class="tag warn">{{ s }}: waiting</span> }
                @else { <span class="tag">{{ s }}</span> }
              }</p>
            }
          </div>
          <span class="tag" [class.good]="a.status === 'APPROVED'" [class.bad]="a.status === 'REJECTED'" [class.warn]="a.status === 'PENDING'">{{ statusName(a.status) }}</span>
        </div>
        @if (a.kind === 'MANUAL_JOURNAL') {
          <div class="table-wrap">
            <table>
              <thead><tr><th>Account</th><th>Line</th><th class="num">Debit</th><th class="num">Credit</th></tr></thead>
              <tbody>
                @for (l of lines(a); track $index) {
                  <tr><td class="ref">{{ l.gl_code }}</td><td>{{ l.narrative || '' }}</td>
                    <td class="num">{{ fmt(l.debit) }}</td><td class="num">{{ fmt(l.credit) }}</td></tr>
                }
              </tbody>
            </table>
          </div>
        }
        @if (a.kind === 'CUSTOMER_ONBOARDING') {
          <p class="small">
            <a [routerLink]="['/customers', a.payload['customer_id']]">Open the customer's record</a> to check their KYC before deciding.
            @for (r of reasons(a); track r) { <span class="tag warn" style="margin-left:6px">{{ r }}</span> }
          </p>
        }
        @if (a.kind === 'CUSTOMER_CHANGE') {
          <p class="small">Why: “{{ a.payload['reason'] }}” · <a [routerLink]="['/customers', a.payload['customer_id']]">Open the customer's record</a></p>
          <div class="table-wrap">
            <table>
              <thead><tr><th>Field</th><th>Now</th><th>After the change</th></tr></thead>
              <tbody>@for (ch of changes(a); track ch.field) { <tr><td>{{ fieldName(ch.field) }}</td><td>{{ ch.before }}</td><td><b>{{ ch.after }}</b></td></tr> }</tbody>
            </table>
          </div>
        }
        @if (a.result_ref && a.kind === 'CUSTOMER_CHANGE') { <p class="small" style="margin-top:10px">Applied to <span class="ref">{{ a.result_ref }}</span> · approved by {{ a.checker_name }}</p> }
        @else if (a.result_ref && a.kind === 'CUSTOMER_ONBOARDING') { <p class="small" style="margin-top:10px">Customer <span class="ref">{{ a.result_ref }}</span> is active · approved by {{ a.checker_name }}</p> }
        @else if (a.result_ref) { <p class="small" style="margin-top:10px">Posted as <a class="ref" [routerLink]="['/journal', a.result_ref]">{{ a.result_ref }}</a> · approved by {{ a.checker_name }}</p> }
        @if (a.reason) { <p class="small" style="margin-top:10px">{{ a.status === 'CANCELLED' ? 'Withdrawn' : 'Rejected by ' + a.checker_name }}: {{ a.reason }}</p> }
        @if (a.status === 'PENDING') {
          <div class="actions">
            @if (a.can_decide) {
              @if (rejecting() === a.id) {
                <input [(ngModel)]="reason" name="reason" placeholder="Reason for rejecting" aria-label="Reason for rejecting" maxlength="300" style="flex:1;min-width:220px">
                <button class="btn danger" type="button" (click)="reject(a)" [disabled]="busy() || !reason.trim()">Reject</button>
                <button class="btn ghost" type="button" (click)="rejecting.set(null)">Cancel</button>
              } @else {
                <button class="btn ghost" type="button" (click)="rejecting.set(a.id); reason = ''">Reject…</button>
                <button class="btn" type="button" (click)="approve(a)" [disabled]="busy()">{{ a.kind === 'CUSTOMER_ONBOARDING' ? 'Approve customer' : a.kind === 'CUSTOMER_CHANGE' ? 'Approve change' : a.kind === 'MANUAL_JOURNAL' || a.kind === 'REVERSAL' ? 'Approve and post' : 'Approve' }}</button>
              }
            } @else if (a.mine) {
              <span class="muted small">Waiting for another officer.</span>
              <button class="btn ghost" type="button" (click)="withdraw(a)" [disabled]="busy()">Withdraw</button>
            } @else {
              <span class="muted small">Your role cannot approve this.</span>
            }
          </div>
        }
      </section>
    } @empty {
      <p class="empty">Nothing here.</p>
    }
  `,
})
export class ApprovalsPage implements OnInit {
  private api = inject(Api);
  readonly list = signal<Approval[]>([]);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly rejecting = signal<string | null>(null);
  status = 'PENDING';
  reason = '';
  readonly fmt = amount;

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.approvals(this.status || undefined).subscribe({ next: (l) => this.list.set(l), error: (e) => this.error.set(message(problem(e).code)) });
  }

  lines(a: Approval): StoredLine[] {
    return (a.payload['lines'] as StoredLine[] | undefined) ?? [];
  }

  kindName(kind: string): string {
    return ({ MANUAL_JOURNAL: 'Manual journal', REVERSAL: 'Reversal', CUSTOMER_ONBOARDING: 'New customer', CUSTOMER_CHANGE: 'Customer change', CALENDAR_SETTINGS: 'Calendar settings', CALENDAR_DAY: 'Calendar day', BUSINESS_DATE_AHEAD: 'Close of business ahead of the system date',
      PRODUCT_SETUP: 'Product', CHARGE_SETUP: 'Charge', ACCOUNT_OPENING: 'Account opening', ACCOUNT_OPENING_HIGH_RISK: 'Account opening (high-risk customer)',
      TRANSFER: 'Transfer above the limit', HOLD_RELEASE: 'Hold release', ACCOUNT_RESTRICTION: 'Posting restriction',
      ACCOUNT_REACTIVATION: 'Reactivation of a dormant account', ACCOUNT_CLOSURE: 'Account closure', ACCOUNT_REVERSAL: 'Reversal of an account movement',
      VAULT_CASH: 'Vault cash', TILL_OPEN: 'Till opening', TILL_CLOSE: 'Till closing', CASH_ABOVE_LIMIT: 'Cash above the limit',
      LOAN_PRODUCT: 'Loan product', LOAN_CLASSES: 'Loan classes and provisions', LOAN_APPROVAL: 'Loan (approval disburses)', LOAN_WRITE_OFF: 'Loan write-off',
      OVERDRAFT: 'Overdraft', BANK_LIMITS: 'Bank limits', STANDING_ORDER: 'Standing order',
      FX_RATES: 'Exchange rates', FX_EXCHANGE: 'Currency exchange',
      TAX_EXEMPTION: 'Withholding tax exemption', AML_RULES: 'AML rules',
      CHEQUE_PAYMENT: 'Cheque payment', CHEQUE_STOP_LIFT: 'Lifting a cheque stop',
      ROLE_CHANGE: 'Role and permissions' } as Record<string, string>)[kind] ?? kind;
  }

  changes(a: Approval): FieldChange[] {
    return (a.payload['changes'] as FieldChange[] | undefined) ?? [];
  }

  fieldName(f: string): string {
    return FIELD_NAMES[f] ?? f;
  }

  reasons(a: Approval): string[] {
    return (a.payload['risk_reasons'] as string[] | undefined) ?? [];
  }

  statusName(status: string): string {
    return ({ PENDING: 'Waiting', APPROVED: 'Approved', REJECTED: 'Rejected', CANCELLED: 'Withdrawn' } as Record<string, string>)[status] ?? status;
  }

  approve(a: Approval): void {
    this.act(this.api.approve(a.id));
  }

  reject(a: Approval): void {
    this.act(this.api.reject(a.id, this.reason.trim()));
  }

  withdraw(a: Approval): void {
    this.act(this.api.reject(a.id, null));
  }

  private act(call: ReturnType<Api['approve']>): void {
    this.busy.set(true);
    this.error.set(null);
    call.subscribe({
      next: () => { this.busy.set(false); this.rejecting.set(null); this.load(); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
