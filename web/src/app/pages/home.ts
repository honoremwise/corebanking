import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Api, Approval, problem } from '../core/api';
import { Session } from '../core/session';
import { ROLE_DUTIES, ROLE_NAMES, message } from '../core/text';

@Component({
  selector: 'cb-home',
  imports: [RouterLink],
  template: `
    @if (session.me(); as me) {
      <div class="page-head">
        <div>
          <h1>Good day, {{ me.full_name.split(' ')[0] }}</h1>
          <p class="muted">{{ me.bank_name }} · business date {{ me.business_date.date }}</p>
        </div>
      </div>
      @if (message()) { <p class="alert" [class.error]="!ok()" [class.ok]="ok()">{{ message() }}</p> }

      <section class="sheet">
        <h2>Waiting for you</h2>
        @if (waiting().length) {
          <table>
            <tbody>
              @for (a of waiting(); track a.id) {
                <tr><td>{{ a.summary }}</td><td class="muted small nowrap">by {{ a.maker_name }}</td></tr>
              }
            </tbody>
          </table>
          <div class="actions"><a class="btn" routerLink="/approvals">Review approvals</a></div>
        } @else {
          <p class="muted">Nothing waits for your approval.</p>
        }
      </section>

      <section class="sheet">
        <h2>Your roles</h2>
        @for (r of me.roles; track r) {
          <p><strong>{{ names[r] }}</strong> <span class="muted">· {{ duties[r] }}</span></p>
        } @empty {
          <p class="muted">You have no role yet: ask an administrator.</p>
        }
      </section>

      @if (session.has('OPERATIONS')) {
        <section class="sheet">
          <h2>End of day</h2>
          <p class="muted">Closes business date {{ me.business_date.date }} and opens the next day. Later phases add interest, fees and loan jobs here. A day after today's date is never opened.</p>
          @if (confirming()) {
            <div class="row">
              <button class="btn danger" type="button" (click)="closeDay()" [disabled]="busy()">Close {{ me.business_date.date }}</button>
              <button class="btn ghost" type="button" (click)="confirming.set(false)">Cancel</button>
            </div>
          } @else {
            <button class="btn" type="button" (click)="confirming.set(true)">Run end of day</button>
          }
        </section>
      }
    }
  `,
})
export class HomePage implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  readonly names = ROLE_NAMES;
  readonly duties = ROLE_DUTIES;
  readonly waiting = signal<Approval[]>([]);
  readonly confirming = signal(false);
  readonly busy = signal(false);
  readonly message = signal<string | null>(null);
  readonly ok = signal(false);

  ngOnInit(): void {
    this.api.approvals('PENDING').subscribe({ next: (list) => this.waiting.set(list.filter((a) => a.can_decide).slice(0, 8)), error: () => undefined });
  }

  closeDay(): void {
    this.busy.set(true);
    this.api.closeDay().subscribe({
      next: (day) => {
        this.busy.set(false);
        this.confirming.set(false);
        this.ok.set(true);
        this.message.set(`Day closed. Business date is now ${day.date}.`);
        this.session.load().subscribe();
      },
      error: (e) => { this.busy.set(false); this.ok.set(false); this.message.set(message(problem(e).code)); },
    });
  }
}
