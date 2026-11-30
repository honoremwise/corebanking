import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, PermissionDef, RoleDef, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

interface Editing { code: string; creating: boolean; name: string; description: string; active: boolean; permissions: Set<string> }

/**
 * Roles and what each may do. An administrator creates a role or changes one; a second administrator approves.
 * Everyone holding a changed role is signed out, and signs in with the new permissions.
 */
@Component({
  selector: 'cb-roles',
  imports: [FormsModule],
  template: `
    <div class="page-head">
      <div><h1>Roles and permissions</h1>
        <p class="muted">A role is a set of permissions; a person's roles add up. Changes wait for a second administrator.</p></div>
      @if (canManage()) { <button class="btn" type="button" (click)="startNew()">New role</button> }
    </div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }

    @if (editing(); as e) {
      <form class="sheet" (ngSubmit)="save(e)">
        <h2>{{ e.creating ? 'New role' : 'Change ' + e.name }}</h2>
        <div class="grid">
          <label>Code<input name="code" class="ref" [(ngModel)]="e.code" [disabled]="!e.creating" maxlength="40" placeholder="BRANCH_OFFICER" required></label>
          <label>Name<input name="name" [(ngModel)]="e.name" maxlength="80" required></label>
          <label class="wide-2">What it is for<input name="desc" [(ngModel)]="e.description" maxlength="300"></label>
          @if (!e.creating) { <label class="check"><input type="checkbox" name="active" [(ngModel)]="e.active"><span>Switched on (off: holders lose its permissions)</span></label> }
        </div>
        <p class="muted small">{{ e.permissions.size }} permissions chosen. Administration permissions cannot be mixed with ones that move or approve money,
          and the audit log cannot be read by a role that changes anything.</p>
        @for (g of groups(); track g.name) {
          <fieldset class="perm-group">
            <legend>{{ g.name }}
              <button class="btn ghost small" type="button" (click)="all(e, g.items, true)">All</button>
              <button class="btn ghost small" type="button" (click)="all(e, g.items, false)">None</button></legend>
            <div class="grid">
              @for (p of g.items; track p.code) {
                <label class="check" [title]="p.code">
                  <input type="checkbox" [name]="'p-' + p.code" [checked]="e.permissions.has(p.code)" (change)="toggle(e, p.code)">
                  <span>{{ p.label }} <span class="tag" [class.bad]="p.kind === 'ADMIN'">{{ kindName(p.kind) }}</span></span>
                </label>
              }
            </div>
          </fieldset>
        }
        <div class="actions"><button class="btn ghost" type="button" (click)="editing.set(null)">Cancel</button>
          <button class="btn" type="submit" [disabled]="busy()">Send for approval</button></div>
      </form>
    }

    <div class="table-wrap"><table>
      <thead><tr><th>Role</th><th>What it is for</th><th class="num">Permissions</th><th class="num">Staff</th><th>Status</th><th></th></tr></thead>
      <tbody>@for (r of roles(); track r.code) {
        <tr><td><b>{{ r.name }}</b> <span class="ref small muted">{{ r.code }}</span>@if (r.built_in) { <span class="tag">built in</span> }</td>
          <td class="small">{{ r.description ?? '' }}</td><td class="num">{{ r.permissions.length }}</td><td class="num">{{ r.staff }}</td>
          <td>{{ r.active ? 'On' : 'Off' }}</td>
          <td class="nowrap"><button class="btn ghost small" type="button" (click)="shown.set(shown() === r.code ? null : r.code)">{{ shown() === r.code ? 'Hide' : 'Permissions' }}</button>
            @if (canManage()) { <button class="btn ghost small" type="button" (click)="startChange(r)">Change</button> }</td></tr>
        @if (shown() === r.code) {
          <tr><td colspan="6" class="small">@for (p of r.permissions; track p) { <span class="tag" [title]="p">{{ label(p) }}</span> } @empty { No permissions. }</td></tr>
        }
      }</tbody>
    </table></div>
  `,
  styles: [`.perm-group { border: 1px solid #E3E7EE; border-radius: 8px; margin: 12px 0; padding: 8px 12px; }
    .perm-group legend { font-weight: 600; padding: 0 6px; } .tag { margin: 2px 4px 2px 0; }`],
})
export class RolesPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly roles = signal<RoleDef[]>([]);
  readonly catalogue = signal<PermissionDef[]>([]);
  readonly editing = signal<Editing | null>(null);
  readonly shown = signal<string | null>(null);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly canManage = computed(() => this.session.can('role.manage'));
  readonly groups = computed(() => {
    const out: { name: string; items: PermissionDef[] }[] = [];
    for (const p of this.catalogue()) {
      let g = out.find((x) => x.name === p.group);
      if (!g) { g = { name: p.group, items: [] }; out.push(g); }
      g.items.push(p);
    }
    return out;
  });

  ngOnInit(): void {
    this.load();
    this.api.permissions().subscribe((p) => this.catalogue.set(p));
  }

  load(): void {
    this.api.roles().subscribe({ next: (r) => this.roles.set(r), error: (e) => this.error.set(message(problem(e).code)) });
  }

  label(code: string): string {
    return this.catalogue().find((p) => p.code === code)?.label ?? code;
  }

  kindName(k: string): string {
    const names: Record<string, string> = { VIEW: 'see', ACT: 'do', APPROVE: 'approve', ADMIN: 'administer' };
    return names[k] ?? k;
  }

  startNew(): void {
    this.notice.set(null);
    this.editing.set({ code: '', creating: true, name: '', description: '', active: true, permissions: new Set() });
  }

  startChange(r: RoleDef): void {
    this.notice.set(null);
    this.editing.set({ code: r.code, creating: false, name: r.name, description: r.description ?? '', active: r.active, permissions: new Set(r.permissions) });
  }

  toggle(e: Editing, code: string): void {
    if (e.permissions.has(code)) e.permissions.delete(code);
    else e.permissions.add(code);
  }

  all(e: Editing, items: PermissionDef[], on: boolean): void {
    for (const p of items) {
      if (on) e.permissions.add(p.code);
      else e.permissions.delete(p.code);
    }
  }

  save(e: Editing): void {
    this.busy.set(true);
    this.error.set(null);
    const body = { code: e.code.trim().toUpperCase(), name: e.name.trim(), description: e.description.trim() || null,
      permissions: [...e.permissions], active: e.active };
    const call = e.creating ? this.api.newRole(body) : this.api.changeRole(e.code, body);
    call.subscribe({
      next: () => { this.busy.set(false); this.editing.set(null); this.notice.set('Sent to another administrator for approval.'); this.load(); },
      error: (err) => { this.busy.set(false); this.error.set(message(problem(err).code)); },
    });
  }
}
