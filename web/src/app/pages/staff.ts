import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, Branch, ROLES, Role, StaffMember, problem } from '../core/api';
import { Session } from '../core/session';
import { ROLE_DUTIES, ROLE_NAMES, message } from '../core/text';

interface Form { id: string | null; username: string; full_name: string; email: string; branch_id: string; roles: Set<Role>; one_time_password: string }

/**
 * Staff and their roles. A new person gets a one-time password, given to them in person, and changes it at their first
 * sign-in. Administrators cannot change their own roles.
 */
@Component({
  selector: 'cb-staff',
  imports: [FormsModule],
  template: `
    <div class="page-head">
      <div><h1>Staff</h1><p class="muted">Who can sign in, and what each person may do. Changing someone's roles signs them out.</p></div>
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
            <label>Email<input name="email" type="email" [(ngModel)]="f.email" maxlength="254"></label>
            <label>Branch<select name="branch" [(ngModel)]="f.branch_id">
              <option value="">All branches (head office)</option>
              @for (b of branches(); track b.id) { @if (b.active) { <option [value]="b.id">{{ b.code }} · {{ b.name }}</option> } }
            </select></label>
            @if (!f.id) {
              <label>One-time password<input name="otp" type="password" [(ngModel)]="f.one_time_password" autocomplete="new-password" minlength="12" required></label>
              <p class="wide muted small">Give it to the person directly, never by email or chat. They change it when they first sign in, then register an authenticator app.</p>
            }
          </div>
          <h2 style="margin-top:16px">Roles</h2>
          <div class="grid">
            @for (r of roles; track r) {
              <label class="check" [title]="duties[r]">
                <input type="checkbox" [name]="'role-' + r" [checked]="f.roles.has(r)" (change)="toggle(f, r)"
                       [disabled]="f.id === session.me()?.id">
                <span>{{ names[r] }} <span class="muted small">· {{ duties[r] }}</span></span>
              </label>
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
                  <input type="password" [(ngModel)]="newOtp" name="newOtp" placeholder="New one-time password" aria-label="New one-time password" autocomplete="new-password">
                  <button class="btn small" type="button" (click)="resetPassword(s)" [disabled]="newOtp.length < 12">Set</button>
                  <button class="btn ghost small" type="button" (click)="resetting.set(null)">Cancel</button>
                } @else {
                  <button class="btn ghost small" type="button" (click)="edit(s)">Change</button>
                  @if (s.id !== session.me()?.id) {
                    @if (s.locked) { <button class="btn ghost small" type="button" (click)="act(s, 'unlock')">Unlock</button> }
                    <button class="btn ghost small" type="button" (click)="resetting.set(s.id); newOtp = ''">New password</button>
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
  readonly roles = ROLES;
  readonly names = ROLE_NAMES;
  readonly duties = ROLE_DUTIES;
  readonly staff = signal<StaffMember[]>([]);
  readonly branches = signal<Branch[]>([]);
  readonly form = signal<Form | null>(null);
  readonly resetting = signal<string | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  newOtp = '';

  ngOnInit(): void {
    this.load();
    this.api.branches().subscribe((b) => this.branches.set(b));
  }

  load(): void {
    this.api.staff().subscribe((s) => this.staff.set(s));
  }

  startNew(): void {
    this.notice.set(null);
    this.form.set({ id: null, username: '', full_name: '', email: '', branch_id: '', roles: new Set(), one_time_password: '' });
  }

  edit(s: StaffMember): void {
    this.notice.set(null);
    this.form.set({ id: s.id, username: s.username, full_name: s.full_name, email: s.email ?? '', branch_id: s.branch_id ?? '',
      roles: new Set(s.roles), one_time_password: '' });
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
    return roles.map((r) => ROLE_NAMES[r]).join(', ') || '—';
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
      this.api.createStaff({ username: f.username.trim().toLowerCase(), full_name: f.full_name.trim(), email: f.email.trim() || null,
        branch_id: f.branch_id || null, roles, one_time_password: f.one_time_password })
        .subscribe({ next: (s) => { this.notice.set(`${s.full_name} can now sign in as ${s.username} with the one-time password.`); done(); }, error: fail });
    }
  }

  act(s: StaffMember, action: 'deactivate' | 'activate' | 'unlock' | 'reset-mfa'): void {
    this.error.set(null);
    this.api.staffAction(s.id, action).subscribe({ next: () => this.load(), error: (e) => this.error.set(message(problem(e).code)) });
  }

  resetPassword(s: StaffMember): void {
    this.error.set(null);
    this.api.resetPassword(s.id, this.newOtp).subscribe({
      next: () => { this.resetting.set(null); this.newOtp = ''; this.notice.set(`New one-time password set for ${s.username}.`); this.load(); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }
}
