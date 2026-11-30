import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, GlAccount, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

@Component({
  selector: 'cb-chart',
  imports: [FormsModule],
  template: `
    <div class="page-head">
      <div><h1>Chart of accounts</h1><p class="muted">Headings group accounts; only postable accounts take entries. "System only" accounts (customer money, loans, interest) are never posted by hand.</p></div>
      @if (session.can('gl.manage') && !adding()) { <button class="btn" type="button" (click)="adding.set(true)">Add an account</button> }
    </div>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    @if (adding()) {
      <section class="sheet">
        <h2>New account</h2>
        <form class="grid" (ngSubmit)="create()">
          <label>Under heading<select name="parent" [(ngModel)]="form.parent_code" required>
            @for (h of headings(); track h.id) { <option [value]="h.code">{{ h.code }} · {{ h.name }}</option> }
          </select></label>
          <label>Code<input name="code" [(ngModel)]="form.code" class="ref" maxlength="20" required></label>
          <label class="wide">Name<input name="name" [(ngModel)]="form.name" maxlength="120" required></label>
          <label class="check"><input type="checkbox" name="postable" [(ngModel)]="form.postable"> Takes entries (not a heading)</label>
          <label class="check"><input type="checkbox" name="manual" [(ngModel)]="form.manual_posting"> Manual journals allowed</label>
          <div class="wide actions">
            <button class="btn ghost" type="button" (click)="adding.set(false)">Cancel</button>
            <button class="btn" type="submit" [disabled]="!form.code || !form.name || !form.parent_code">Add</button>
          </div>
        </form>
      </section>
    }
    <div class="table-wrap">
      <table>
        <thead><tr><th>Code</th><th>Name</th><th>Type</th><th>Currency</th><th>Posting</th>@if (session.can('gl.manage')) { <th></th> }</tr></thead>
        <tbody>
          @for (a of accounts(); track a.id) {
            <tr [class.heading]="!a.postable">
              <td class="ref">{{ a.code }}</td>
              <td [style.padding-left.px]="a.parent_id ? 28 : 12">
                @if (editing() === a.id) {
                  <input [(ngModel)]="editName" name="editName" maxlength="120" style="width:100%">
                } @else {
                  {{ a.name }} @if (!a.active) { <span class="tag bad">Closed</span> }
                }
              </td>
              <td class="small">{{ typeName(a.type) }}</td>
              <td class="small">{{ a.currency }}</td>
              <td class="small">@if (a.postable) { {{ a.manual_posting ? 'Manual and system' : 'System only' }} } @else { <span class="muted">Heading</span> }</td>
              @if (session.can('gl.manage')) {
                <td class="nowrap">
                  @if (a.postable) {
                    @if (editing() === a.id) {
                      <button class="btn small" type="button" (click)="save(a, a.active)">Save</button>
                      <button class="btn ghost small" type="button" (click)="editing.set(null)">Cancel</button>
                    } @else {
                      <button class="btn ghost small" type="button" (click)="editing.set(a.id); editName = a.name">Rename</button>
                      <button class="btn ghost small" type="button" (click)="editName = a.name; save(a, !a.active)">{{ a.active ? 'Close' : 'Reopen' }}</button>
                    }
                  }
                </td>
              }
            </tr>
          }
        </tbody>
      </table>
    </div>
  `,
})
export class ChartPage implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  readonly accounts = signal<GlAccount[]>([]);
  readonly headings = computed(() => this.accounts().filter((a) => !a.postable));
  readonly adding = signal(false);
  readonly editing = signal<string | null>(null);
  readonly error = signal<string | null>(null);
  editName = '';
  form = { code: '', name: '', parent_code: '', postable: true, manual_posting: true };

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.glAccounts().subscribe((a) => this.accounts.set(a));
  }

  typeName(t: string): string {
    return ({ ASSET: 'Asset', LIABILITY: 'Liability', EQUITY: 'Equity', INCOME: 'Income', EXPENSE: 'Expense' } as Record<string, string>)[t] ?? t;
  }

  create(): void {
    this.error.set(null);
    this.api.createGlAccount({ ...this.form, code: this.form.code.trim(), name: this.form.name.trim() }).subscribe({
      next: () => { this.adding.set(false); this.form = { code: '', name: '', parent_code: '', postable: true, manual_posting: true }; this.load(); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  save(a: GlAccount, active: boolean): void {
    this.error.set(null);
    this.api.updateGlAccount(a.id, { name: this.editName.trim() || a.name, active, manual_posting: a.manual_posting }).subscribe({
      next: () => { this.editing.set(null); this.load(); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }
}
