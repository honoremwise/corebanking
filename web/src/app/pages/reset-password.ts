import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Api, problem } from '../core/api';
import { message } from '../core/text';

/** Opened from the link in a "reset your password" email: choose a new password, then sign in as usual. */
@Component({
  selector: 'cb-reset-password',
  imports: [FormsModule, RouterLink],
  template: `
    <div class="signin">
      <div class="middle">
        <div class="card">
          <div class="mark"><span class="logo"><svg width="34" height="34" viewBox="0 0 32 32" aria-hidden="true"><rect width="32" height="32" rx="8" fill="#1B2438"/><path d="M10 23V9h2.6l6.8 9.4V9H22v14h-2.6l-6.8-9.4V23z" fill="#2ED3A0"/></svg> Nezal <small>Corebanking</small></span></div>
          @if (done()) {
            <h1>Password saved</h1>
            <p class="lead">Sign in with it. The first time, you set up an authenticator app; after that, you type its code.</p>
            <a class="btn" routerLink="/sign-in">Go to sign in</a>
          } @else if (!token) {
            <h1>Link not complete</h1>
            <p class="lead">Open the link from the email again, or ask for a new one.</p>
            <a class="btn" routerLink="/sign-in">Back to sign in</a>
          } @else {
            <h1>Choose your password</h1>
            <p class="lead">At least 12 characters; a short sentence works well.</p>
            @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
            <form (ngSubmit)="save()">
              <label>New password
                <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><input class="has-toggle" name="new" [type]="show() ? 'text' : 'password'" [(ngModel)]="newPassword" autocomplete="new-password" required minlength="12" autofocus>
                  <button class="toggle" type="button" (click)="show.set(!show())" [attr.aria-label]="show() ? 'Hide password' : 'Show password'" [attr.aria-pressed]="show()">@if (show()) { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 3l18 18"/><path d="M10.6 5.1A10 10 0 0 1 12 5c6.4 0 10 7 10 7a17 17 0 0 1-3.2 4.1M6.6 6.6A17 17 0 0 0 2 12s3.6 7 10 7a9.7 9.7 0 0 0 5.4-1.6"/><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2"/></svg> } @else { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/></svg> }</button></div>
              </label>
              <label>Type it again
                <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><input name="again" [type]="show() ? 'text' : 'password'" [(ngModel)]="again" autocomplete="new-password" required></div>
              </label>
              <button class="btn" type="submit" [disabled]="busy() || newPassword.length < 12">Save new password</button>
            </form>
            <p class="note"><a routerLink="/sign-in">Back to sign in</a></p>
          }
        </div>
      </div>
      <footer>© {{ year }} Nezal</footer>
    </div>
  `,
})
export class ResetPasswordPage implements OnInit {
  private api = inject(Api);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly done = signal(false);
  readonly show = signal(false);
  readonly year = new Date().getFullYear();
  token = '';
  newPassword = '';
  again = '';

  ngOnInit(): void {
    this.token = new URLSearchParams(location.search).get('token') ?? '';
    // The token stays out of the address bar and the browser history once read.
    history.replaceState(null, '', '/reset-password');
    // Hands the page its CSRF cookie, needed to send the new password.
    this.api.authState().subscribe({ error: () => this.error.set(message('offline')) });
  }

  save(): void {
    if (this.newPassword !== this.again) {
      this.error.set(message('passwords_differ'));
      return;
    }
    this.busy.set(true);
    this.error.set(null);
    this.api.resetWithLink(this.token, this.newPassword).subscribe({
      next: () => { this.busy.set(false); this.newPassword = ''; this.again = ''; this.done.set(true); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }
}
