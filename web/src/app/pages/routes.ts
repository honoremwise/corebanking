import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, ApprovalRoute, Branch, RoleDef, problem } from '../core/api';
import { Session } from '../core/session';
import { amount, message } from '../core/text';

interface Editing {
  id: string | null; kind: string; name: string; priority: string; min_amount: string; max_amount: string; branch_id: string;
  submit_roles: Set<string>; steps: string[]; active: boolean;
}

/**
 * Approval routes: for a kind of request, who may submit it and which roles approve it, level after level, by amount
 * and by the branch asking. One administrator sets a route; a second approves it.
 */
@Component({
  selector: 'cb-routes',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Approval routes</h1>
      <p class="muted">A request no route matches is approved as usual: once, by anyone with its approve permission. Routes are tried by priority
        (lowest first); the first that matches and lets the person submit decides. If routes match but none lets them submit, the request is refused.
        Amounts are in RWF (foreign amounts are converted at the mid rate).</p></div>
      @if (session.can('approval.routes.manage')) { <button class="btn" type="button" (click)="start(null)">New route</button> }</div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
    <div class="table-wrap"><table>
      <thead><tr><th>Request</th><th>Route</th><th class="num">Priority</th><th>Amount (RWF)</th><th>From branch</th><th>Who may submit</th><th>Approved by, in order</th><th></th></tr></thead>
      <tbody>@for (r of routes(); track r.id) {
        <tr [class.muted]="!r.active"><td class="small">{{ r.kind }}</td><td><b>{{ r.name }}</b>@if (!r.active) { <span class="tag">off</span> }</td>
          <td class="num">{{ r.priority }}</td><td class="small nowrap">{{ range(r) }}</td><td class="small">{{ r.branch_code ?? 'Any' }}</td>
          <td class="small">{{ r.submit_roles.length ? names(r.submit_roles) : 'Anyone allowed' }}</td>
          <td class="small">{{ names(r.steps, ' → ') }}</td>
          <td>@if (session.can('approval.routes.manage')) { <button class="btn ghost small" type="button" (click)="start(r)">Change</button> }</td></tr>
      } @empty { <tr><td colspan="8" class="muted">No routes: every request is approved once, by permission.</td></tr> }</tbody></table></div>

    @if (editing(); as e) {
      <form class="sheet grid" style="margin-top:16px" (ngSubmit)="save(e)">
        <h2 class="wide">{{ e.id ? 'Change route' : 'New route' }}</h2>
        <label>Request<select name="k" [(ngModel)]="e.kind" required>@for (k of kinds(); track k) { <option [value]="k">{{ k }}</option> }</select></label>
        <label>Name<input name="n" [(ngModel)]="e.name" maxlength="120" required placeholder="Write-offs above 10M"></label>
        <label>Priority<input name="p" class="num" [(ngModel)]="e.priority"></label>
        <label>From amount (RWF)<input name="mn" class="num" [(ngModel)]="e.min_amount" placeholder="any"></label>
        <label>Up to amount (RWF)<input name="mx" class="num" [(ngModel)]="e.max_amount" placeholder="any"></label>
        <label>Requests from branch<select name="b" [(ngModel)]="e.branch_id"><option value="">Any branch</option>
          @for (b of branches(); track b.id) { <option [value]="b.id">{{ b.code }} · {{ b.name }}</option> }</select></label>
        <fieldset class="wide"><legend>Only these roles may submit (none ticked: anyone allowed today)</legend>
          @for (r of roleList(); track r.code) {
            <label class="check"><input type="checkbox" [name]="'s' + r.code" [checked]="e.submit_roles.has(r.code)" (change)="toggle(e.submit_roles, r.code)"><span>{{ r.name }}</span></label>
          }</fieldset>
        <div class="wide"><b>Approved by, in order</b>
          @for (s of e.steps; track $index; let i = $index) {
            <div class="row" style="margin-top:6px"><span class="muted">Level {{ i + 1 }}</span>
              <select [name]="'st' + i" [(ngModel)]="e.steps[i]">@for (r of roleList(); track r.code) { <option [value]="r.code">{{ r.name }}</option> }</select>
              <button class="btn ghost small" type="button" (click)="e.steps.splice(i, 1)" [disabled]="e.steps.length === 1">Remove</button></div>
          }
          @if (e.steps.length < 5) { <button class="btn ghost small" type="button" style="margin-top:6px" (click)="e.steps.push(roleList()[0]?.code ?? '')">Add a level</button> }
        </div>
        @if (e.id) { <label class="check wide"><input type="checkbox" name="act" [(ngModel)]="e.active"><span>In use</span></label> }
        <div class="wide actions"><button class="btn ghost" type="button" (click)="editing.set(null)">Cancel</button>
          <button class="btn" type="submit" [disabled]="busy()">Ask another administrator</button></div>
        <p class="wide muted small">Each level needs a different person, never the one who asked. Nothing happens until the last level approves.</p>
      </form>
    }
  `,
})
export class RoutesPage implements OnInit {
  private api = inject(Api);
  readonly session = inject(Session);
  readonly routes = signal<ApprovalRoute[]>([]);
  readonly kinds = signal<string[]>([]);
  readonly roleList = signal<RoleDef[]>([]);
  readonly branches = signal<Branch[]>([]);
  readonly editing = signal<Editing | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);

  ngOnInit(): void {
    this.load();
    this.api.approvalRouteKinds().subscribe((k) => this.kinds.set(k));
    this.api.roles().subscribe({ next: (r) => this.roleList.set(r.filter((x) => x.active)), error: () => undefined });
    this.api.branches().subscribe({ next: (b) => this.branches.set(b), error: () => undefined });
  }

  load(): void {
    this.api.approvalRoutes().subscribe({ next: (r) => this.routes.set(r), error: (e) => this.error.set(message(problem(e).code)) });
  }

  names(codes: string[], sep = ', '): string {
    return codes.map((c) => this.roleList().find((r) => r.code === c)?.name ?? c).join(sep);
  }

  range(r: ApprovalRoute): string {
    if (r.min_amount === null && r.max_amount === null) return 'Any';
    if (r.max_amount === null) return 'From ' + amount(String(r.min_amount));
    if (r.min_amount === null) return 'Up to ' + amount(String(r.max_amount));
    return amount(String(r.min_amount)) + ' – ' + amount(String(r.max_amount));
  }

  toggle(set: Set<string>, code: string): void {
    if (set.has(code)) set.delete(code); else set.add(code);
  }

  start(r: ApprovalRoute | null): void {
    this.notice.set(null);
    this.error.set(null);
    this.editing.set(r ? { id: r.id, kind: r.kind, name: r.name, priority: String(r.priority), min_amount: r.min_amount ?? '',
      max_amount: r.max_amount ?? '', branch_id: r.branch_id ?? '', submit_roles: new Set(r.submit_roles), steps: [...r.steps], active: r.active }
      : { id: null, kind: this.kinds()[0] ?? '', name: '', priority: '100', min_amount: '', max_amount: '', branch_id: '', submit_roles: new Set(),
        steps: [this.roleList()[0]?.code ?? ''], active: true });
  }

  save(e: Editing): void {
    const n = (v: string) => (v.trim() ? v.replace(/[,\s]/g, '') : null);
    this.busy.set(true);
    this.error.set(null);
    this.api.saveApprovalRoute({ id: e.id, kind: e.kind, name: e.name, priority: Number(e.priority || 100), min_amount: n(e.min_amount),
      max_amount: n(e.max_amount), branch_id: e.branch_id || null, submit_roles: [...e.submit_roles], steps: e.steps, active: e.active }).subscribe({
      next: () => { this.busy.set(false); this.editing.set(null); this.notice.set('Sent to another administrator for approval.'); },
      error: (err) => { this.busy.set(false); this.error.set(message(problem(err).code)); },
    });
  }
}
