import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { Api, CalendarInfo, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

const WEEKDAYS: [number, string][] = [[1, 'Monday'], [2, 'Tuesday'], [3, 'Wednesday'], [4, 'Thursday'], [5, 'Friday'], [6, 'Saturday'], [7, 'Sunday']];

/**
 * Close of business and the bank's calendar. The processing date is the bank's working day; the system date is the
 * real one. Every calendar change, and closing ahead of the system date, waits for a second operations officer.
 */
@Component({
  selector: 'cb-calendar',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="page-head">
      <div><h1>Close of business</h1>
        <p class="muted">Close the processing date and open the next working day. The system date is the real date: it never moves.</p></div>
    </div>
    @if (notice()) { <p class="alert ok">{{ notice() }}</p> }
    @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }

    @if (info(); as i) {
      <div class="cols">
        <section class="sheet">
          <h2>Dates</h2>
          <dl class="facts">
            <dt>Processing date</dt><dd><b>{{ i.processing_date }}</b></dd>
            <dt>System date</dt><dd>{{ i.system_date }}</dd>
            <dt>Next working day</dt><dd>{{ i.next_working_day }}
              @if (i.next_too_far_ahead) { <span class="tag bad">too far ahead</span> }
              @else if (i.next_needs_authoriser) { <span class="tag warn">ahead: needs an authoriser</span> }</dd>
          </dl>
          @if (canRun()) {
            <div class="actions">
              @if (confirming()) {
                <span class="small">Close {{ i.processing_date }} and open {{ i.next_working_day }}?</span>
                <button class="btn ghost" type="button" (click)="confirming.set(false)">Cancel</button>
                <button class="btn danger" type="button" (click)="close()" [disabled]="busy()">Run close of business</button>
              } @else {
                <button class="btn" type="button" (click)="confirming.set(true)" [disabled]="i.next_too_far_ahead">Close {{ i.processing_date }}</button>
              }
            </div>
          }
        </section>

        @if (i.test_mode && canRun()) {
          <section class="sheet">
            <h2>Test mode</h2>
            <p class="muted small">Move the processing date forward, running close of business for every working day on the way
              (interest, charges, maturities). To go back, reset the demo: <code>docker compose run --rm migrate reset-demo</code>.</p>
            <form class="row" (ngSubmit)="move()">
              <label>Move to<input type="date" name="to" [(ngModel)]="moveTo" [min]="i.processing_date"></label>
              <button class="btn" type="submit" style="align-self:flex-end" [disabled]="busy() || !moveTo">Move the processing date</button>
            </form>
          </section>
        }
      </div>

      <section class="sheet">
        <h2>Working week and limits</h2>
        <div class="weekdays">
          @for (d of weekdays; track d[0]) {
            <label class="check"><input type="checkbox" [name]="'wd' + d[0]" [checked]="week().has(d[0])" (change)="toggleDay(d[0])" [disabled]="!canRun()"> {{ d[1] }}</label>
          }
        </div>
        <div class="grid" style="margin-top:14px">
          <label>Close of business may run ahead of the system date by (days)
            <input type="number" name="ahead" min="0" max="10" [(ngModel)]="ahead" [disabled]="!canRun()"></label>
          <label>Value dates may go back by (days)
            <input type="number" name="back" min="0" max="365" [(ngModel)]="back" [disabled]="!canRun()"></label>
        </div>
        <p class="muted small" style="margin:10px 0 0">Interest accrues for every calendar day, open or closed. Changes wait for another operations officer.</p>
        @if (canRun()) {
          <div class="actions"><button class="btn" type="button" (click)="saveSettings()" [disabled]="busy() || !week().size">Send for authorisation</button></div>
        }
      </section>

      <section class="sheet">
        <h2>Holidays and special working days</h2>
        <div class="table-wrap" style="margin-bottom:14px">
          <table>
            <thead><tr><th>Date</th><th>Day</th><th>What</th><th>Kind</th><th></th></tr></thead>
            <tbody>
              @for (d of i.days; track d.date) {
                <tr [class.muted]="d.date <= i.processing_date">
                  <td class="nowrap">{{ d.date }}</td><td>{{ weekday(d.date) }}</td><td>{{ d.name }}</td>
                  <td><span class="tag" [class.bad]="d.kind === 'HOLIDAY'" [class.good]="d.kind === 'WORKING'">{{ d.kind === 'HOLIDAY' ? 'Closed' : 'Open' }}</span></td>
                  <td class="num">@if (canRun() && d.date > i.processing_date) { <button class="btn ghost small" type="button" (click)="remove(d.date)">Remove…</button> }</td>
                </tr>
              } @empty { <tr><td colspan="5" class="empty">No holidays or special days.</td></tr> }
            </tbody>
          </table>
        </div>
        @if (canRun()) {
          <form class="grid" (ngSubmit)="addDay()">
            <label>Date<input type="date" name="ddate" [(ngModel)]="dayDate" [min]="i.next_working_day" required></label>
            <label>Kind<select name="dkind" [(ngModel)]="dayKind"><option value="HOLIDAY">Holiday (closed)</option><option value="WORKING">Special working day (open)</option></select></label>
            <label>Name<input name="dname" [(ngModel)]="dayName" maxlength="120" placeholder="e.g. Eid al-Fitr" required></label>
            <div class="row" style="align-self:end"><button class="btn" type="submit" [disabled]="busy() || !dayDate || !dayName.trim()">Send for authorisation</button></div>
          </form>
        }
      </section>
      <p class="muted small">Requests wait under <a routerLink="/approvals">Approvals</a>.</p>
    } @else if (!error()) {
      <p class="empty">Loading…</p>
    }
  `,
})
export class CalendarPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly info = signal<CalendarInfo | null>(null);
  readonly week = signal<Set<number>>(new Set());
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly busy = signal(false);
  readonly confirming = signal(false);
  readonly canRun = computed(() => this.session.can('cob.run', 'cob.test_mode', 'calendar.settings', 'calendar.days'));
  readonly weekdays = WEEKDAYS;
  ahead = 4;
  back = 30;
  moveTo = '';
  dayDate = '';
  dayKind = 'HOLIDAY';
  dayName = '';

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.api.calendar().subscribe({
      next: (i) => {
        this.info.set(i);
        this.week.set(new Set(i.settings.working_days));
        this.ahead = i.settings.max_days_ahead;
        this.back = i.settings.back_value_days;
      },
      error: (e) => this.error.set(message(problem(e).code)),
    });
  }

  weekday(date: string): string {
    return WEEKDAYS[(new Date(date + 'T12:00:00').getDay() + 6) % 7][1];
  }

  toggleDay(d: number): void {
    const w = new Set(this.week());
    if (w.has(d)) w.delete(d); else w.add(d);
    this.week.set(w);
  }

  close(): void {
    this.run(this.api.closeDay(), (r) => {
      this.confirming.set(false);
      return r.approval_id
        ? `Close of business up to ${r.next} is ahead of the system date: it waits for another operations officer under Approvals.`
        : `Day closed. The processing date is now ${r.date}.`;
    });
  }

  move(): void {
    this.run(this.api.moveDate(this.moveTo), (d) => `Test mode: the processing date is now ${d.date}.`);
  }

  saveSettings(): void {
    this.run(this.api.calendarSettings({ working_days: [...this.week()].sort(), max_days_ahead: Number(this.ahead), back_value_days: Number(this.back) }),
      () => 'Calendar change sent for authorisation.');
  }

  addDay(): void {
    this.run(this.api.addCalendarDay({ date: this.dayDate, kind: this.dayKind, name: this.dayName.trim() }), () => {
      this.dayDate = '';
      this.dayName = '';
      return 'Sent for authorisation.';
    });
  }

  remove(date: string): void {
    this.run(this.api.removeCalendarDay(date), () => `Removing ${date}: sent for authorisation.`);
  }

  private run<T>(call: Observable<T>, done: (r: T) => string): void {
    this.busy.set(true);
    this.error.set(null);
    this.notice.set(null);
    call.subscribe({
      next: (r) => { this.busy.set(false); this.notice.set(done(r)); this.load(); this.session.load().subscribe(); },
      error: (e) => { this.busy.set(false); this.confirming.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
