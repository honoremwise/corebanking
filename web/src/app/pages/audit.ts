import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, AuditLine } from '../core/api';

@Component({
  selector: 'cb-audit',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Audit log</h1><p class="muted">Every sign-in, change and posting, newest first. These records cannot be changed or deleted.</p></div></div>
    <form class="row" (ngSubmit)="search(1)" style="margin-bottom:14px">
      <label>Username<input name="username" [(ngModel)]="username"></label>
      <label>Record type<select name="entity" [(ngModel)]="entity">
        <option value="">All</option><option value="staff">Staff</option><option value="journal">Journal</option>
        <option value="approval">Approval</option><option value="gl_account">Account</option><option value="branch">Branch</option>
        <option value="business_date">Business date</option>
      </select></label>
      <button class="btn ghost" type="submit" style="align-self:flex-end">Find</button>
    </form>
    <div class="table-wrap">
      <table>
        <thead><tr><th>When</th><th>Who</th><th>What</th><th>Record</th><th>Details</th><th>From</th></tr></thead>
        <tbody>
          @for (l of lines(); track l.id) {
            <tr>
              <td class="nowrap small">{{ l.at.slice(0, 19).replace('T', ' ') }}</td>
              <td>{{ l.username || '—' }}</td>
              <td><code>{{ l.action }}</code></td>
              <td class="small">{{ l.entity }} <span class="ref">{{ l.entity_id }}</span></td>
              <td class="small"><code>{{ details(l) }}</code></td>
              <td class="small ref">{{ l.ip }}</td>
            </tr>
          } @empty { <tr><td colspan="6" class="empty">Nothing found.</td></tr> }
        </tbody>
      </table>
    </div>
    <div class="actions">
      @if (page() > 1) { <button class="btn ghost small" type="button" (click)="search(page() - 1)">Newer</button> }
      @if (more()) { <button class="btn ghost small" type="button" (click)="search(page() + 1)">Older</button> }
    </div>
  `,
})
export class AuditPage implements OnInit {
  private api = inject(Api);
  readonly lines = signal<AuditLine[]>([]);
  readonly page = signal(1);
  readonly more = signal(false);
  username = '';
  entity = '';

  ngOnInit(): void {
    this.search(1);
  }

  search(page: number): void {
    this.api.audit({ username: this.username.trim(), entity: this.entity, page }).subscribe((p) => {
      this.lines.set(p.items);
      this.page.set(p.page);
      this.more.set(p.more);
    });
  }

  details(l: AuditLine): string {
    const text = JSON.stringify(l.details);
    return text === '{}' ? '' : text.length > 120 ? text.slice(0, 117) + '…' : text;
  }
}
