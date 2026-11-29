import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Api, Branch, problem } from '../core/api';
import { message } from '../core/text';

@Component({
  selector: 'cb-branches',
  imports: [FormsModule],
  template: `
    <div class="page-head"><div><h1>Branches</h1><p class="muted">Staff belong to a branch; tellers and tills will too.</p></div></div>
    @if (error()) { <p class="alert error">{{ error() }}</p> }
    <section class="sheet">
      <h2>Add a branch</h2>
      <form class="row" (ngSubmit)="add()">
        <label>Code<input name="code" [(ngModel)]="code" class="ref" maxlength="10" style="width:110px" required></label>
        <label style="flex:1">Name<input name="name" [(ngModel)]="name" maxlength="120" required></label>
        <button class="btn" type="submit" style="align-self:flex-end" [disabled]="!code.trim() || !name.trim()">Add</button>
      </form>
    </section>
    <div class="table-wrap">
      <table>
        <thead><tr><th>Code</th><th>Name</th><th>Status</th><th></th></tr></thead>
        <tbody>
          @for (b of branches(); track b.id) {
            <tr><td class="ref">{{ b.code }}</td><td>{{ b.name }}</td>
              <td><span class="tag" [class.good]="b.active">{{ b.active ? 'Open' : 'Closed' }}</span></td>
              <td class="num"><button class="btn ghost small" type="button" (click)="toggle(b)">{{ b.active ? 'Close' : 'Reopen' }}</button></td></tr>
          } @empty { <tr><td colspan="4" class="empty">No branches yet.</td></tr> }
        </tbody>
      </table>
    </div>
  `,
})
export class BranchesPage implements OnInit {
  private api = inject(Api);
  readonly branches = signal<Branch[]>([]);
  readonly error = signal<string | null>(null);
  code = '';
  name = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.branches().subscribe((b) => this.branches.set(b));
  }

  add(): void {
    this.error.set(null);
    this.api.saveBranch({ code: this.code.trim(), name: this.name.trim(), active: true }).subscribe({
      next: () => { this.code = ''; this.name = ''; this.load(); },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  toggle(b: Branch): void {
    this.api.saveBranch({ code: b.code, name: b.name, active: !b.active }, b.id).subscribe({
      next: () => this.load(),
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }
}
