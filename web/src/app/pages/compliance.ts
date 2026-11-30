import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { AmlAlert, AmlRule, Api, KycDue, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

type Tab = 'alerts' | 'kyc' | 'rules' | 'cash';

/** Compliance: AML alerts from close of business, the KYC review queue, the monitoring rules and the cash transaction report. */
@Component({
  selector: 'cb-compliance',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head"><div><h1>AML and KYC</h1>
      <p class="muted">Every close of business screens the day's movements against the rules. Review each alert: close it with the explanation, or report it to the FIU.</p></div></div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    <div class="seg" role="tablist">
      <button type="button" [class.on]="tab() === 'alerts'" (click)="show('alerts')">Alerts</button>
      <button type="button" [class.on]="tab() === 'kyc'" (click)="show('kyc')">KYC reviews</button>
      <button type="button" [class.on]="tab() === 'rules'" (click)="show('rules')">Rules</button>
      <button type="button" [class.on]="tab() === 'cash'" (click)="show('cash')">Cash transaction report</button>
    </div>

    @if (tab() === 'alerts') {
      <form class="row" (ngSubmit)="loadAlerts()" style="margin:12px 0">
        <label>Status<select name="ast" [(ngModel)]="alertStatus"><option value="OPEN">Open</option><option value="CLOSED">Closed</option>
          <option value="REPORTED">Reported to the FIU</option><option value="">All</option></select></label>
        <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button></form>
      <div class="table-wrap"><table>
        <thead><tr><th>Alert</th><th>Day</th><th>Rule</th><th>Customer</th><th>Account</th><th class="num">Amount</th><th>What</th><th>Status</th></tr></thead>
        <tbody>@for (a of alerts(); track a.id) {
          <tr [class.sel]="picked()?.id === a.id" (click)="picked.set(a)" style="cursor:pointer">
            <td class="ref">{{ a.number }}</td><td class="nowrap">{{ a.business_date }}</td><td>{{ a.rule_name }}</td>
            <td><a [routerLink]="['/customers', a.customer_id]">{{ a.customer }}</a>@if (a.pep) { <span class="tag bad">PEP</span> }</td>
            <td class="ref small">@if (a.account_id) { <a [routerLink]="['/accounts', a.account_id]">{{ a.account_number }}</a> }</td>
            <td class="num">{{ fmt(a.amount) }}</td><td class="small">{{ a.details }}</td>
            <td>{{ a.status }}@if (a.str_reference) { <span class="muted small"> {{ a.str_reference }}</span> }</td></tr>
        } @empty { <tr><td colspan="8" class="muted">No alerts.</td></tr> }</tbody></table></div>
      @if (picked(); as a) {
        @if (a.status === 'OPEN' && session.can('aml.decide')) {
          <form class="sheet grid" style="margin-top:12px" (ngSubmit)="decide(a.id)">
            <h2 class="wide">Decide {{ a.number }}</h2>
            <label>Outcome<select name="out" [(ngModel)]="outcome"><option value="CLOSED">Explained: close</option><option value="REPORTED">Suspicious: reported to the FIU</option></select></label>
            @if (outcome === 'REPORTED') { <label>STR reference<input name="str" [(ngModel)]="strRef" maxlength="60" required></label> }
            <label class="wide">Reason<input name="note" [(ngModel)]="note" maxlength="400" required></label>
            <div class="wide actions"><button class="btn" type="submit" [disabled]="busy()">Record the decision</button></div>
          </form>
        } @else if (a.outcome_note) {
          <p class="small" style="margin-top:12px">{{ a.number }}: {{ a.outcome_note }} — {{ a.decided_by }}</p>
        }
      }
    }

    @if (tab() === 'kyc') {
      <p class="muted small" style="margin:12px 0">Active customers due for review within 30 days, or overdue. High risk every year, medium every two, low every three.</p>
      <div class="table-wrap"><table>
        <thead><tr><th>Customer</th><th>Risk</th><th>Branch</th><th>Due</th><th>Last review</th><th class="num">Open alerts</th><th></th></tr></thead>
        <tbody>@for (k of kyc(); track k.id) {
          <tr><td><a [routerLink]="['/customers', k.id]">{{ k.display_name }}</a> <span class="muted small">{{ k.number }}</span>@if (k.pep) { <span class="tag bad">PEP</span> }</td>
            <td>{{ k.risk_rating }}</td><td>{{ k.branch_code }}</td>
            <td class="nowrap">@if (k.overdue) { <span class="tag bad">{{ k.kyc_review_due }}</span> } @else { {{ k.kyc_review_due }} }</td>
            <td class="nowrap">{{ k.last_kyc_review ?? '—' }}</td><td class="num">{{ k.open_alerts }}</td>
            <td>@if (session.can('kyc.review')) { <button class="btn ghost small" type="button" (click)="review(k.id)">Record review</button> }</td></tr>
        } @empty { <tr><td colspan="7" class="muted">No reviews due.</td></tr> }</tbody></table></div>
    }

    @if (tab() === 'rules') {
      <div class="table-wrap" style="margin-top:12px"><table>
        <thead><tr><th>Rule</th><th>What it looks for</th><th class="num">Threshold (RWF)</th><th>On</th></tr></thead>
        <tbody>@for (r of rules(); track r.code) {
          <tr><td><b>{{ r.name }}</b></td><td class="small">{{ r.description }}</td>
            <td class="num">@if (session.can('aml.rules.change')) { <input class="num" style="width:130px" [name]="'t' + r.code" [(ngModel)]="r.threshold"> } @else { {{ fmt(r.threshold) }} }</td>
            <td>@if (session.can('aml.rules.change')) { <input type="checkbox" [name]="'e' + r.code" [(ngModel)]="r.enabled"> } @else { {{ r.enabled ? 'Yes' : 'No' }} }</td></tr>
        }</tbody></table></div>
      @if (session.can('aml.rules.change')) { <button class="btn ghost" type="button" style="margin-top:8px" (click)="saveRules()" [disabled]="busy()">Ask another compliance officer</button> }
    }

    @if (tab() === 'cash') {
      <form class="row" (ngSubmit)="loadCash()" style="margin:12px 0">
        <label>From<input name="cf" type="date" [(ngModel)]="cashFrom"></label><label>To<input name="ct" type="date" [(ngModel)]="cashTo"></label>
        <button class="btn ghost" type="submit" style="align-self:flex-end">Show</button></form>
      @if (cash(); as c) {
        <p class="small">Cash deposits and withdrawals of {{ fmt(c.threshold) }} RWF or more, {{ c.from }} to {{ c.to }}.</p>
        <div class="table-wrap"><table>
          <thead><tr><th>Day</th><th>Entry</th><th>Kind</th><th>Customer</th><th>Document</th><th>Account</th><th class="num">Amount</th></tr></thead>
          <tbody>@for (r of c.rows; track r.ref) {
            <tr><td class="nowrap">{{ r.business_date }}</td><td class="ref small">{{ r.ref }}</td><td>{{ r.kind }}</td><td>{{ r.customer }} <span class="muted small">{{ r.customer_number }}</span></td>
              <td class="small">{{ r.id_type }} {{ r.id_number }}</td><td class="ref small">{{ r.account_number }}</td><td class="num">{{ fmt(r.amount) }}</td></tr>
          } @empty { <tr><td colspan="7" class="muted">None in this period.</td></tr> }</tbody></table></div>
      }
    }
  `,
})
export class CompliancePage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly tab = signal<Tab>('alerts');
  readonly alerts = signal<AmlAlert[]>([]);
  readonly picked = signal<AmlAlert | null>(null);
  readonly kyc = signal<KycDue[]>([]);
  readonly rules = signal<AmlRule[]>([]);
  readonly cash = signal<CashReport | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly fmt = (v: string | number | null | undefined) => (v === null || v === undefined ? '' : amount(String(v)));
  alertStatus = 'OPEN';
  outcome = 'CLOSED';
  note = '';
  strRef = '';
  cashFrom = '';
  cashTo = '';

  ngOnInit(): void {
    this.loadAlerts();
  }

  show(t: Tab): void {
    this.tab.set(t);
    if (t === 'kyc') this.api.kycQueue().subscribe((k) => this.kyc.set(k));
    if (t === 'rules') this.api.amlRules().subscribe((r) => this.rules.set(r));
    if (t === 'cash') this.loadCash();
  }

  loadAlerts(): void {
    this.picked.set(null);
    this.api.amlAlerts(this.alertStatus || undefined).subscribe({ next: (a) => this.alerts.set(a), error: (e) => this.error.set(message(problem(e).code)) });
  }

  loadCash(): void {
    this.api.amlCashReport<CashReport>(this.cashFrom || undefined, this.cashTo || undefined).subscribe((c) => this.cash.set(c));
  }

  decide(id: string): void {
    this.run(this.api.decideAlert(id, { outcome: this.outcome, note: this.note.trim(), str_reference: this.strRef.trim() || null }), () => {
      this.note = '';
      this.strRef = '';
      this.loadAlerts();
      return 'Decision recorded.';
    });
  }

  review(id: string): void {
    const note = prompt('What did the review find (documents seen, changes)?');
    if (!note || !note.trim()) return;
    this.run(this.api.kycReview(id, note.trim()), (r) => {
      this.api.kycQueue().subscribe((k) => this.kyc.set(k));
      return `Review recorded. Next review due ${r.next_due}.`;
    });
  }

  saveRules(): void {
    this.run(this.api.saveAmlRules(this.rules().map((r) => ({ code: r.code, threshold: String(r.threshold).replace(/[,\s]/g, ''), enabled: r.enabled }))),
      () => 'Sent to another compliance officer for approval.');
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.notice.set(done(r)); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}

interface CashReport {
  from: string; to: string; threshold: string;
  rows: { business_date: string; ref: string; kind: string; amount: string; account_number: string; customer_number: string; customer: string;
    id_type: string | null; id_number: string | null }[];
}
