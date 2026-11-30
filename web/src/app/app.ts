import { Component, OnInit, inject, signal } from '@angular/core';
import { NavigationEnd, Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { filter } from 'rxjs';
import { Api } from './core/api';
import { Session } from './core/session';
import { ROLE_NAMES } from './core/text';

@Component({
  selector: 'cb-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  template: `
    @if (bare()) {
      <router-outlet />
    } @else if (session.me(); as me) {
      <div class="shell">
        <nav class="side" aria-label="Main">
          <div class="brand">
            <a class="logo" routerLink="/" aria-label="Nezal Corebanking, home"><svg width="28" height="28" viewBox="0 0 32 32" aria-hidden="true"><rect width="32" height="32" rx="8" fill="#1B2438"/><path d="M10 23V9h2.6l6.8 9.4V9H22v14h-2.6l-6.8-9.4V23z" fill="#2ED3A0"/></svg> Nezal <small>Corebanking</small></a>
            <div class="bank">{{ me.bank_name }}<small>{{ me.branch ? me.branch.name : 'All branches' }}</small></div>
          </div>
          <a routerLink="/" routerLinkActive="on" [routerLinkActiveOptions]="{ exact: true }">Home</a>
          <a routerLink="/approvals" routerLinkActive="on">Approvals @if (pending()) { <span class="count">{{ pending() }}</span> }</a>
          @if (session.has('CUSTOMER_SERVICE', 'COMPLIANCE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', 'CREDIT_OFFICER', 'CREDIT_MANAGER', 'AUDITOR')) {
            <p class="group">Customers</p>
            <a routerLink="/customers" routerLinkActive="on" [routerLinkActiveOptions]="{ exact: true }">Customers</a>
            @if (session.has('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')) {
              <a routerLink="/customers/new" routerLinkActive="on">Open a customer</a>
            }
          }
          @if (session.has('CUSTOMER_SERVICE', 'COMPLIANCE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', 'CREDIT_OFFICER', 'CREDIT_MANAGER', 'AUDITOR', 'FINANCE')) {
            <a routerLink="/accounts" routerLinkActive="on">Accounts</a>
            <a routerLink="/loans" routerLinkActive="on">Loans</a>
            <a routerLink="/overdrafts" routerLinkActive="on">Overdrafts and limits</a>
            <a routerLink="/cheques" routerLinkActive="on">Cheques</a>
          }
          <a routerLink="/products" routerLinkActive="on">Products and charges</a>
          <a routerLink="/currencies" routerLinkActive="on">Currencies and rates</a>
          @if (session.has('COMPLIANCE', 'AUDITOR')) {
            <a routerLink="/compliance" routerLinkActive="on">AML and KYC</a>
          }
          @if (session.has('TELLER', 'HEAD_TELLER', 'BRANCH_MANAGER', 'AUDITOR')) {
            <a routerLink="/teller" routerLinkActive="on">Teller and vault</a>
          }
          @if (session.has('FINANCE', 'AUDITOR')) {
            <p class="group">General ledger</p>
            <a routerLink="/journal" routerLinkActive="on">Journal</a>
            <a routerLink="/trial-balance" routerLinkActive="on">Trial balance</a>
            <a routerLink="/reports" routerLinkActive="on">Financial reports</a>
            <a routerLink="/returns" routerLinkActive="on">BNR returns</a>
          }
          <a routerLink="/chart" routerLinkActive="on">Chart of accounts</a>
          @if (session.has('OPERATIONS', 'FINANCE', 'AUDITOR', 'ADMIN')) {
            <p class="group">Operations</p>
            <a routerLink="/close-of-business" routerLinkActive="on">Close of business</a>
          }
          @if (session.has('ADMIN', 'AUDITOR')) {
            <p class="group">Administration</p>
            @if (session.has('ADMIN')) {
              <a routerLink="/staff" routerLinkActive="on">Staff</a>
              <a routerLink="/branches" routerLinkActive="on">Branches</a>
            }
            <a routerLink="/audit" routerLinkActive="on">Audit log</a>
          }
          <div class="me">
            <strong>{{ me.full_name }}</strong>
            {{ roleNames(me.roles) }}
            <br><button type="button" (click)="signOut()">Sign out</button>
          </div>
        </nav>
        <div>
          <header class="top">
            @if (me.test_mode) { <span class="tag bad" title="Dates can be moved and the demo reset">TEST MODE</span> }
            <span class="day">Processing date <b [class.ahead]="me.business_date.date !== me.system_time.slice(0, 10)">{{ me.business_date.date }}</b>
              @if (me.business_date.status !== 'OPEN') { <span class="tag warn">Close of business running</span> }</span>
            <span class="day">System date <span class="sys">{{ me.system_time.slice(0, 10) }} {{ me.system_time.slice(11, 16) }}</span></span>
          </header>
          <main><router-outlet /></main>
        </div>
      </div>
    } @else {
      <router-outlet />
    }
  `,
})
export class App implements OnInit {
  readonly session = inject(Session);
  private api = inject(Api);
  private router = inject(Router);
  readonly bare = signal(App.isBare(location.pathname));
  readonly pending = signal(0);

  ngOnInit(): void {
    this.router.events.pipe(filter((e) => e instanceof NavigationEnd)).subscribe((e) => {
      this.bare.set(App.isBare((e as NavigationEnd).urlAfterRedirects));
      if (!this.bare() && this.session.me()) this.countPending();
    });
  }

  /** Pages shown without the back office frame: signing in and resetting a password. */
  static isBare(url: string): boolean {
    return url.startsWith('/sign-in') || url.startsWith('/reset-password');
  }

  countPending(): void {
    this.api.approvals('PENDING').subscribe({ next: (list) => this.pending.set(list.filter((a) => a.can_decide).length), error: () => undefined });
  }

  roleNames(roles: string[]): string {
    return roles.map((r) => ROLE_NAMES[r] ?? r).join(', ') || 'No role yet';
  }

  signOut(): void {
    this.api.logout().subscribe({ complete: () => { this.session.me.set(null); location.assign('/sign-in'); } });
  }
}
