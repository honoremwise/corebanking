import { Component, Input, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { Api, Entry, GlAccount, JournalRow, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message, sum } from '../core/text';

@Component({
  selector: 'cb-journal',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Journal</h1><p class="muted">Every posted entry, newest first. Entries are never changed: a mistake is reversed.</p></div>
      @if (session.can('journal.post')) { <a class="btn" routerLink="/journal/new">New manual journal</a> }
    </div>
    <form class="row" (ngSubmit)="search(1)" style="margin-bottom:14px">
      <input name="q" [(ngModel)]="q" placeholder="Reference or description" aria-label="Reference or description" style="flex:1;min-width:200px">
      <label>From<input name="from" type="date" [(ngModel)]="from"></label>
      <label>To<input name="to" type="date" [(ngModel)]="to"></label>
      <button class="btn ghost" type="submit">Find</button>
    </form>
    <div class="table-wrap">
      <table>
        <thead><tr><th>Reference</th><th>Date</th><th>Description</th><th>Source</th><th>Made / approved by</th><th class="num">Amount</th></tr></thead>
        <tbody>
          @for (r of rows(); track r.ref) {
            <tr class="link" (click)="open(r.ref)">
              <td><a class="ref" [routerLink]="['/journal', r.ref]">{{ r.ref }}</a></td>
              <td class="nowrap">{{ r.business_date }}</td>
              <td>{{ r.narrative }} @if (r.reversed) { <span class="tag bad">Reversed</span> }</td>
              <td><span class="tag">{{ r.source }}</span></td>
              <td class="small">{{ r.maker }}@if (r.checker) { <span class="muted"> / {{ r.checker }}</span> }</td>
              <td class="num">{{ fmt(r.total) }}</td>
            </tr>
          } @empty {
            <tr><td colspan="6" class="empty">No entries.</td></tr>
          }
        </tbody>
      </table>
    </div>
    <div class="actions">
      @if (page() > 1) { <button class="btn ghost small" type="button" (click)="search(page() - 1)">Newer</button> }
      @if (more()) { <button class="btn ghost small" type="button" (click)="search(page() + 1)">Older</button> }
    </div>
  `,
})
export class JournalPage implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  private router = inject(Router);
  readonly rows = signal<JournalRow[]>([]);
  readonly page = signal(1);
  readonly more = signal(false);
  readonly fmt = amount;
  q = '';
  from = '';
  to = '';

  ngOnInit(): void {
    this.search(1);
  }

  search(page: number): void {
    this.api.journal({ q: this.q, from: this.from, to: this.to, page }).subscribe((p) => {
      this.rows.set(p.items);
      this.page.set(p.page);
      this.more.set(p.more);
    });
  }

  open(ref: string): void {
    this.router.navigate(['/journal', ref]);
  }
}

@Component({
  selector: 'cb-entry',
  imports: [FormsModule, RouterLink],
  template: `
    <p class="small"><a routerLink="/journal">← Journal</a></p>
    @if (entry(); as e) {
      <div class="page-head">
        <div>
          <h1 class="ref" style="font-size:22px">{{ e.ref }}</h1>
          <p>{{ e.narrative }}</p>
          <p class="muted small">Business date {{ e.business_date }} · value date {{ e.value_date }} · {{ e.source }} ·
            made by {{ e.maker }}@if (e.checker) { , approved by {{ e.checker }} }</p>
          @if (e.reversal_of) { <p class="small">Reverses <a class="ref" [routerLink]="['/journal', e.reversal_of]">{{ e.reversal_of }}</a></p> }
          @if (e.reversed_by) { <p class="small"><span class="tag bad">Reversed</span> by <a class="ref" [routerLink]="['/journal', e.reversed_by]">{{ e.reversed_by }}</a></p> }
        </div>
      </div>
      <div class="table-wrap">
        <table>
          <thead><tr><th>Account</th><th>Name</th><th>Line</th><th class="num">Debit</th><th class="num">Credit</th></tr></thead>
          <tbody>
            @for (l of e.lines; track $index) {
              <tr><td class="ref">{{ l.gl_code }}</td><td>{{ l.gl_name }}</td><td class="small">{{ l.narrative || '' }}</td>
                <td class="num">{{ l.debit !== '0.00' ? fmt(l.debit) : '' }}</td><td class="num">{{ l.credit !== '0.00' ? fmt(l.credit) : '' }}</td></tr>
            }
          </tbody>
          <tfoot><tr><td colspan="3">{{ e.lines[0].currency }}</td><td class="num">{{ fmt(total(e, 'debit')) }}</td><td class="num">{{ fmt(total(e, 'credit')) }}</td></tr></tfoot>
        </table>
      </div>
      @if (session.can('journal.reverse') && !e.reversal_of && !e.reversed_by) {
        <section class="sheet" style="margin-top:16px">
          <h2>Reverse this entry</h2>
          <p class="muted small">Books the mirror image once another finance officer approves it.</p>
          @if (done()) { <p class="alert ok">Reversal requested: it waits in Approvals.</p> }
          @if (error()) { <p class="alert error">{{ error() }}</p> }
          <form class="row" (ngSubmit)="reverse(e)">
            <input name="reason" [(ngModel)]="reason" placeholder="Why" aria-label="Reason" maxlength="200" style="flex:1;min-width:240px" required>
            <button class="btn ghost" type="submit" [disabled]="!reason.trim() || done()">Request reversal</button>
          </form>
        </section>
      }
    } @else if (error()) { <p class="alert error">{{ error() }}</p> }
  `,
})
export class EntryPage implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  @Input() ref = '';
  readonly entry = signal<Entry | null>(null);
  readonly error = signal<string | null>(null);
  readonly done = signal(false);
  readonly fmt = amount;
  reason = '';

  ngOnInit(): void {
    this.api.entry(this.ref).subscribe({ next: (e) => this.entry.set(e), error: (e) => this.error.set(message(problem(e).code)) });
  }

  total(e: Entry, side: 'debit' | 'credit'): string {
    return sum(e.lines.map((l) => l[side]));
  }

  reverse(e: Entry): void {
    this.error.set(null);
    this.api.requestReversal(e.ref, this.reason.trim()).subscribe({
      next: () => this.done.set(true),
      error: (err) => this.error.set(message(problem(err).code)),
    });
  }
}

interface DraftLine { gl_code: string; debit: string; credit: string; narrative: string }

@Component({
  selector: 'cb-new-journal',
  imports: [FormsModule, RouterLink],
  template: `
    <p class="small"><a routerLink="/journal">← Journal</a></p>
    <div class="page-head">
      <div><h1>New manual journal</h1><p class="muted">Checked now, posted when another finance officer approves it. Customer, loan and interest accounts are posted by the system only.</p></div>
    </div>
    @if (error()) { <p class="alert error">{{ error() }}@if (field()) { <span class="small"> ({{ field() }})</span> }</p> }
    <form (ngSubmit)="submit()">
      <section class="sheet">
        <div class="grid">
          <label class="wide">Description<input name="narrative" [(ngModel)]="narrative" maxlength="300" required></label>
          <label>Value date (optional)<input name="value_date" type="date" [(ngModel)]="valueDate"></label>
        </div>
      </section>
      <datalist id="postable">
        @for (a of postable(); track a.id) { <option [value]="a.code">{{ a.code }} · {{ a.name }}</option> }
      </datalist>
      <div class="table-wrap">
        <table>
          <thead><tr><th style="width:150px">Account</th><th>Name</th><th>Line description</th><th class="num" style="width:170px">Debit</th><th class="num" style="width:170px">Credit</th><th></th></tr></thead>
          <tbody>
            @for (l of lines(); track $index; let i = $index) {
              <tr>
                <td><input [name]="'gl' + i" [(ngModel)]="l.gl_code" list="postable" class="ref" style="width:130px" [attr.aria-label]="'Account, line ' + (i + 1)"></td>
                <td class="small">{{ nameOf(l.gl_code) }}</td>
                <td><input [name]="'n' + i" [(ngModel)]="l.narrative" maxlength="300" style="width:100%" [attr.aria-label]="'Description, line ' + (i + 1)"></td>
                <td><input class="num" [name]="'d' + i" [(ngModel)]="l.debit" (ngModelChange)="touch()" inputmode="decimal" style="width:150px" [attr.aria-label]="'Debit, line ' + (i + 1)"></td>
                <td><input class="num" [name]="'c' + i" [(ngModel)]="l.credit" (ngModelChange)="touch()" inputmode="decimal" style="width:150px" [attr.aria-label]="'Credit, line ' + (i + 1)"></td>
                <td>@if (lines().length > 2) { <button class="btn ghost small" type="button" (click)="removeLine(i)" [attr.aria-label]="'Remove line ' + (i + 1)">×</button> }</td>
              </tr>
            }
          </tbody>
          <tfoot>
            <tr>
              <td colspan="3"><button class="btn ghost small" type="button" (click)="addLine()">Add a line</button>
                <span class="balance" [class.ok]="balanced()" [class.off]="!balanced()" style="margin-left:12px">{{ balanced() ? 'Balanced' : 'Difference ' + fmt(difference()) }}</span></td>
              <td class="num">{{ fmt(totals().debit) }}</td><td class="num">{{ fmt(totals().credit) }}</td><td></td>
            </tr>
          </tfoot>
        </table>
      </div>
      <div class="actions">
        <a class="btn ghost" routerLink="/journal">Cancel</a>
        <button class="btn" type="submit" [disabled]="busy() || !balanced() || !narrative.trim()">Send for approval</button>
      </div>
    </form>
  `,
})
export class NewJournalPage implements OnInit {
  private api = inject(Api);
  private router = inject(Router);
  readonly accounts = signal<GlAccount[]>([]);
  readonly postable = computed(() => this.accounts().filter((a) => a.postable && a.active && a.manual_posting));
  readonly lines = signal<DraftLine[]>([this.blank(), this.blank()]);
  readonly version = signal(0);
  readonly totals = computed(() => {
    this.version();
    return { debit: sum(this.lines().map((l) => l.debit)), credit: sum(this.lines().map((l) => l.credit)) };
  });
  readonly balanced = computed(() => this.totals().debit === this.totals().credit && this.totals().debit !== '0.00');
  readonly difference = computed(() => {
    const d = this.totals().debit;
    const c = this.totals().credit;
    const cents = (v: string) => BigInt(v.replace('.', ''));
    const diff = cents(d) - cents(c);
    const abs = (diff < 0n ? -diff : diff).toString().padStart(3, '0');
    return abs.slice(0, -2) + '.' + abs.slice(-2);
  });
  readonly error = signal<string | null>(null);
  readonly field = signal<string | null>(null);
  readonly busy = signal(false);
  readonly fmt = amount;
  narrative = '';
  valueDate = '';

  ngOnInit(): void {
    this.api.glAccounts().subscribe((a) => this.accounts.set(a));
  }

  blank(): DraftLine {
    return { gl_code: '', debit: '', credit: '', narrative: '' };
  }

  touch(): void {
    this.version.update((v) => v + 1);
  }

  addLine(): void {
    this.lines.update((l) => [...l, this.blank()]);
  }

  removeLine(i: number): void {
    this.lines.update((l) => l.filter((_, j) => j !== i));
    this.touch();
  }

  nameOf(code: string): string {
    return this.accounts().find((a) => a.code === code.trim())?.name ?? '';
  }

  submit(): void {
    this.busy.set(true);
    this.error.set(null);
    this.field.set(null);
    const clean = (v: string) => v.replace(/[,\s]/g, '') || null;
    const lines = this.lines().filter((l) => l.gl_code.trim() || l.debit || l.credit)
      .map((l) => ({ gl_code: l.gl_code.trim(), debit: clean(l.debit), credit: clean(l.credit), narrative: l.narrative.trim() || null }));
    this.api.requestJournal({ narrative: this.narrative.trim(), value_date: this.valueDate || null, lines }).subscribe({
      next: () => this.router.navigate(['/approvals']),
      error: (e) => {
        this.busy.set(false);
        const p = problem(e);
        this.error.set(message(p.code));
        this.field.set(p.field ? p.field.replace(/^lines\.(\d+)\..*/, (_, n) => 'line ' + (Number(n) + 1)) : null);
      },
    });
  }
}
