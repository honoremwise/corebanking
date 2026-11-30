import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { FormsModule } from '@angular/forms';
import { Api, Branch, Role, RoleDef, StaffMember, problem } from '../core/api';
import { Session } from '../core/session';
import { ROLE_NAMES, message } from '../core/text';

interface Form { id: string | null; username: string; full_name: string; email: string; branch_id: string; roles: Set<Role> }

/**
 * Staff and their roles. A new person gets a one-time password, given to them in person, and changes it at their first
 * sign-in. Administrators cannot change their own roles.
 */
@Component({
  selector: 'cb-staff',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Staff</h1><p class="muted">Who can sign in, and which roles they hold (<a routerLink="/roles">what each role may do</a>). Changing someone's roles signs them out.</p></div>
      @if (!form()) { <button class="btn" type="button" (click)="startNew()">Add a person</button> }
    </div>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }

    @if (form(); as f) {
      <section class="sheet">
        <h2>{{ f.id ? 'Change ' + f.full_name : 'New member of staff' }}</h2>
        <form (ngSubmit)="save(f)">
          <div class="grid">
            @if (!f.id) { <label>Username<input name="username" [(ngModel)]="f.username" class="ref" maxlength="40" required autocomplete="off"></label> }
            <label>Full name<input name="full_name" [(ngModel)]="f.full_name" maxlength="120" required></label>
            <label>Email<input name="email" type="email" [(ngModel)]="f.email" maxlength="254" [required]="!f.id"></label>
            <label>Branch<select name="branch" [(ngModel)]="f.branch_id">
              <option value="">All branches (head office)</option>
              @for (b of branches(); track b.id) { @if (b.active) { <option [value]="b.id">{{ b.code }} · {{ b.name }}</option> } }
            </select></label>
            @if (!f.id) {
              <p class="wide muted small">They get a welcome email with a link to choose their own password (it works for 3 days), then
                set up an authenticator app when they first sign in. Nobody else ever knows their password.</p>
            }
          </div>
          <h2 style="margin-top:16px">Roles</h2>
          <div class="grid">
            @for (d of roleDefs(); track d.code) {
              @if (d.active || f.roles.has(d.code)) {
                <label class="check" [title]="d.description ?? ''">
                  <input type="checkbox" [name]="'role-' + d.code" [checked]="f.roles.has(d.code)" (change)="toggle(f, d.code)"
                         [disabled]="f.id === session.me()?.id">
                  <span>{{ d.name }}@if (!d.active) { <span class="tag bad">switched off</span> } <span class="muted small">· {{ d.description ?? '' }} ({{ d.permissions.length }} permissions)</span></span>
                </label>
              }
            }
          </div>
          @if (f.id === session.me()?.id) { <p class="muted small">Another administrator changes your roles.</p> }
          <div class="actions">
            <button class="btn ghost" type="button" (click)="form.set(null)">Cancel</button>
            <button class="btn" type="submit" [disabled]="busy()">Save</button>
          </div>
        </form>
      </section>
    }

    <div class="table-wrap">
      <table>
        <thead><tr><th>Name</th><th>Username</th><th>Branch</th><th>Roles</th><th>Status</th><th></th></tr></thead>
        <tbody>
          @for (s of staff(); track s.id) {
            <tr>
              <td>{{ s.full_name }}<br><span class="muted small">{{ s.email }}</span></td>
              <td class="ref">{{ s.username }}</td>
              <td class="small">{{ branchName(s.branch_id) }}</td>
              <td class="small">{{ roleList(s.roles) }}</td>
              <td>
                @if (!s.active) { <span class="tag bad">Deactivated</span> }
                @else if (s.locked) { <span class="tag bad">Locked</span> }
                @else if (s.must_change_password) { <span class="tag warn">First sign-in pending</span> }
                @else if (!s.mfa_enabled) { <span class="tag warn">No authenticator yet</span> }
                @else { <span class="tag good">Active</span> }
                @if (s.last_login_at) { <br><span class="muted small">Last sign-in {{ s.last_login_at.slice(0, 16).replace('T', ' ') }}</span> }
              </td>
              <td class="nowrap">
                @if (resetting() === s.id) {
                  <span class="small">Email {{ s.email }} a link to choose a new password?</span>
                  <button class="btn small" type="button" (click)="sendLink(s)">Send link</button>
                  <button class="btn ghost small" type="button" (click)="resetting.set(null)">Cancel</button>
                } @else {
                  <button class="btn ghost small" type="button" (click)="edit(s)">Change</button>
                  @if (s.id !== session.me()?.id) {
                    @if (s.locked) { <button class="btn ghost small" type="button" (click)="act(s, 'unlock')">Unlock</button> }
                    @if (s.email && s.active) { <button class="btn ghost small" type="button" (click)="resetting.set(s.id)">Send password link</button> }
                    @if (s.mfa_enabled) { <button class="btn ghost small" type="button" (click)="act(s, 'reset-mfa')">New authenticator</button> }
                    <button class="btn ghost small" type="button" (click)="act(s, s.active ? 'deactivate' : 'activate')">{{ s.active ? 'Deactivate' : 'Reactivate' }}</button>
                  }
                }
              </td>
            </tr>
          }
        </tbody>
      </table>
    </div>
  `,
})
export class StaffPage implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  readonly roleDefs = signal<RoleDef[]>([]);
  readonly staff = signal<StaffMember[]>([]);
  readonly branches = signal<Branch[]>([]);
  readonly form = signal<Form | null>(null);
  readonly resetting = signal<string | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);

  ngOnInit(): void {
    this.load();
    this.api.branches().subscribe((b) => this.branches.set(b));
    this.api.roles().subscribe((r) => this.roleDefs.set(r));
  }

  load(): void {
    this.api.staff().subscribe((s) => this.staff.set(s));
  }

  startNew(): void {
    this.notice.set(null);
    this.form.set({ id: null, username: '', full_name: '', email: '', branch_id: '', roles: new Set() });
  }

  edit(s: StaffMember): void {
    this.notice.set(null);
    this.form.set({ id: s.id, username: s.username, full_name: s.full_name, email: s.email ?? '', branch_id: s.branch_id ?? '',
      roles: new Set(s.roles) });
  }

  toggle(f: Form, r: Role): void {
    if (f.roles.has(r)) f.roles.delete(r);
    else f.roles.add(r);
  }

  branchName(id: string | null): string {
    if (!id) return 'All branches';
    return this.branches().find((b) => b.id === id)?.name ?? '';
  }

  roleList(roles: Role[]): string {
    return roles.map((r) => this.roleDefs().find((d) => d.code === r)?.name ?? ROLE_NAMES[r] ?? r).join(', ') || '—';
  }

  save(f: Form): void {
    this.busy.set(true);
    this.error.set(null);
    const roles = [...f.roles];
    const done = () => { this.busy.set(false); this.form.set(null); this.load(); };
    const fail = (e: unknown) => { this.busy.set(false); this.error.set(message(problem(e).code)); };
    if (f.id) {
      this.api.updateStaff(f.id, { full_name: f.full_name.trim(), email: f.email.trim() || null, branch_id: f.branch_id || null, roles })
        .subscribe({ next: () => { this.notice.set('Saved.'); done(); }, error: fail });
    } else {
      this.api.createStaff({ username: f.username.trim().toLowerCase(), full_name: f.full_name.trim(), email: f.email.trim(),
        branch_id: f.branch_id || null, roles })
        .subscribe({ next: (s) => { this.notice.set(`Welcome email sent to ${s.email}: ${s.full_name} chooses a password, then signs in as ${s.username}.`); done(); }, error: fail });
    }
  }

  act(s: StaffMember, action: 'deactivate' | 'activate' | 'unlock' | 'reset-mfa'): void {
    this.error.set(null);
    this.api.staffAction(s.id, action).subscribe({ next: () => this.load(), error: (e) => this.error.set(message(problem(e).code)) });
  }

  sendLink(s: StaffMember): void {
    this.error.set(null);
    this.api.sendPasswordLink(s.id).subscribe({
      next: () => { this.resetting.set(null); this.notice.set(`Link sent to ${s.email}. It works once, for 24 hours.`); this.load(); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }
}
