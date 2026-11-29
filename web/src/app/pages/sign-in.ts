import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import QRCode from 'qrcode';
import { Api, AuthState, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

type Step = 'password' | 'change_password' | 'mfa_setup' | 'mfa' | 'email_code' | 'forgot' | 'forgot_sent';

/** Password, then (first time) a new password and an authenticator app, then the app's six-digit code. */
@Component({
  selector: 'cb-sign-in',
  imports: [FormsModule],
  template: `
    <div class="signin">
      <div class="middle">
        <div class="card">
          <div class="mark"><span class="logo"><svg width="34" height="34" viewBox="0 0 32 32" aria-hidden="true"><rect width="32" height="32" rx="8" fill="#1B2438"/><path d="M10 23V9h2.6l6.8 9.4V9H22v14h-2.6l-6.8-9.4V23z" fill="#2ED3A0"/></svg> Nezal <small>Corebanking</small></span></div>

          @switch (step()) {
            @case ('password') {
              <h1>Welcome back</h1>
              <p class="lead">Sign in to Nezal Corebanking.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              <form (ngSubmit)="login()">
                <label>Username
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-7 8-7s8 3 8 7"/></svg><input name="username" [(ngModel)]="username" autocomplete="username" placeholder="firstname.lastname" required autofocus></div>
                </label>
                <label>Password
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><input class="has-toggle" name="password" [type]="show() ? 'text' : 'password'" [(ngModel)]="password" autocomplete="current-password" required>
                  <button class="toggle" type="button" (click)="show.set(!show())" [attr.aria-label]="show() ? 'Hide password' : 'Show password'" [attr.aria-pressed]="show()">@if (show()) { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 3l18 18"/><path d="M10.6 5.1A10 10 0 0 1 12 5c6.4 0 10 7 10 7a17 17 0 0 1-3.2 4.1M6.6 6.6A17 17 0 0 0 2 12s3.6 7 10 7a9.7 9.7 0 0 0 5.4-1.6"/><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2"/></svg> } @else { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/></svg> }</button></div>
                </label>
                <button class="btn" type="submit" [disabled]="busy() || !username || !password">Continue</button>
              </form>
              <p class="note">Bank staff only. Every sign-in is recorded.<br>
                <button class="linkish" type="button" (click)="startForgot()">Forgot your password?</button></p>
            }
            @case ('forgot') {
              <h1>Reset your password</h1>
              <p class="lead">Type your username. We will email a link to the address on your staff record.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              <form (ngSubmit)="forgot()">
                <label>Username
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-7 8-7s8 3 8 7"/></svg><input name="forgot-username" [(ngModel)]="username" autocomplete="username" placeholder="firstname.lastname" required autofocus></div>
                </label>
                <button class="btn" type="submit" [disabled]="busy() || !username.trim()">Email me a link</button>
              </form>
              <p class="note"><button class="linkish" type="button" (click)="backToSignIn()">Back to sign in</button></p>
            }
            @case ('forgot_sent') {
              <h1>Check your email</h1>
              <p class="lead">If <b>{{ username.trim() }}</b> has an email address on file, a link to reset the password is on its way. It works once, for 30 minutes.</p>
              <p class="lead">No email? Ask an administrator to check your address, or to reset your password.</p>
              <button class="btn" type="button" (click)="backToSignIn()">Back to sign in</button>
            }
            @case ('change_password') {
              <h1>Choose your password</h1>
              <p class="lead">Replace the one-time password you were given. At least 12 characters; a short sentence works well.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              <form (ngSubmit)="changePassword()">
                <label>New password
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><input class="has-toggle" name="new" [type]="show() ? 'text' : 'password'" [(ngModel)]="newPassword" autocomplete="new-password" required minlength="12">
                  <button class="toggle" type="button" (click)="show.set(!show())" [attr.aria-label]="show() ? 'Hide password' : 'Show password'" [attr.aria-pressed]="show()">@if (show()) { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 3l18 18"/><path d="M10.6 5.1A10 10 0 0 1 12 5c6.4 0 10 7 10 7a17 17 0 0 1-3.2 4.1M6.6 6.6A17 17 0 0 0 2 12s3.6 7 10 7a9.7 9.7 0 0 0 5.4-1.6"/><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2"/></svg> } @else { <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/></svg> }</button></div>
                </label>
                <label>Type it again
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><input name="again" [type]="show() ? 'text' : 'password'" [(ngModel)]="again" autocomplete="new-password" required></div>
                </label>
                <button class="btn" type="submit" [disabled]="busy() || newPassword.length < 12">Save password</button>
              </form>
            }
            @case ('mfa_setup') {
              <h1>Set up your authenticator</h1>
              <p class="lead">Scan this code with an authenticator app on your phone (Google Authenticator, Microsoft Authenticator, Authy…), then type the six-digit code it shows.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              @if (qr()) { <img class="qr" [src]="qr()" alt="QR code to scan with your authenticator app"> }
              @if (secret()) { <p class="small muted" style="text-align:center">Or type this key in the app:</p><p class="secret ref">{{ secret() }}</p> }
              <form (ngSubmit)="verify()">
                <label>Six-digit code<input class="code" name="code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required></label>
                <button class="btn" type="submit" [disabled]="busy() || code.length !== 6">Confirm</button>
              </form>
              @if (emailHint()) {
                <p class="note">No smartphone?
                  <button class="linkish" type="button" (click)="sendEmailCode()" [disabled]="busy()">Send a code to my email instead</button></p>
              }
            }
            @case ('mfa') {
              <h1>Check your phone</h1>
              <p class="lead">Type the six-digit code your authenticator app shows for this bank.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              <form (ngSubmit)="verify()">
                <label>Six-digit code
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="6" y="3" width="12" height="18" rx="2"/><path d="M11 17h2"/></svg><input class="code" name="code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required autofocus></div>
                </label>
                <button class="btn" type="submit" [disabled]="busy() || code.length !== 6">Sign in</button>
              </form>
              @if (emailHint()) {
                <p class="note">No phone with you?
                  <button class="linkish" type="button" (click)="sendEmailCode()" [disabled]="busy()">Send a code to my email instead</button></p>
              }
            }
            @case ('email_code') {
              <h1>Check your email</h1>
              <p class="lead">We sent a six-digit code to <b>{{ emailHint() }}</b>. It works once, for 10 minutes.</p>
              @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }
              <form (ngSubmit)="verify()">
                <label>Code from the email
                  <div class="field"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="m3 7 9 6 9-6"/></svg><input class="code" name="email-code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required autofocus></div>
                </label>
                <button class="btn" type="submit" [disabled]="busy() || code.length !== 6">Sign in</button>
              </form>
              <p class="note">No email yet? Check spam, or
                <button class="linkish" type="button" (click)="sendEmailCode()" [disabled]="busy()">send a new code</button>.<br>
                <button class="linkish" type="button" (click)="useApp()">Use my authenticator app instead</button></p>
            }
          }
        </div>
        <p class="under">Nezal Corebanking · double-entry ledger, maker-checker approvals, full audit trail</p>
      </div>
      <footer>© {{ year }} Nezal</footer>
    </div>
  `,
})
export class SignInPage implements OnInit {
  private api = inject(Api);
  private session = inject(Session);
  readonly step = signal<Step>('password');
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly qr = signal<string | null>(null);
  readonly secret = signal<string | null>(null);
  readonly show = signal(false);
  readonly emailHint = signal<string | null>(null);
  private appStep: Step = 'mfa';
  readonly year = new Date().getFullYear();
  username = '';
  password = '';
  newPassword = '';
  again = '';
  code = '';

  ngOnInit(): void {
    this.api.authState().subscribe({ next: (s) => this.go(s), error: () => this.error.set(message('offline')) });
  }

  login(): void {
    this.run(this.api.login(this.username.trim(), this.password), () => { this.password = ''; });
  }

  /** A code by email in place of the app's (for staff without their phone). */
  sendEmailCode(): void {
    if (this.step() !== 'email_code') this.appStep = this.step();
    this.busy.set(true);
    this.error.set(null);
    this.api.mfaEmail().subscribe({
      next: (r) => { this.busy.set(false); this.emailHint.set(r.email); this.code = ''; this.step.set('email_code'); },
      error: (e) => {
        this.busy.set(false);
        const p = problem(e);
        if (p.code === 'sign_in_again' || p.code === 'locked') this.step.set('password');
        this.error.set(message(p.code));
      },
    });
  }

  useApp(): void {
    this.error.set(null);
    this.code = '';
    this.step.set(this.appStep);
  }

  startForgot(): void {
    this.error.set(null);
    this.password = '';
    this.step.set('forgot');
  }

  forgot(): void {
    this.busy.set(true);
    this.error.set(null);
    this.api.forgot(this.username.trim()).subscribe({
      next: () => { this.busy.set(false); this.step.set('forgot_sent'); },
      error: (e) => { this.busy.set(false); this.error.set(message(problem(e).code)); },
    });
  }

  backToSignIn(): void {
    this.error.set(null);
    this.step.set('password');
  }

  changePassword(): void {
    if (this.newPassword !== this.again) {
      this.error.set(message('passwords_differ'));
      return;
    }
    this.run(this.api.changePassword(this.newPassword), () => { this.newPassword = ''; this.again = ''; });
  }

  verify(): void {
    this.run(this.api.mfa(this.code.trim(), this.step() === 'email_code' ? 'email' : 'app'), () => { this.code = ''; });
  }

  private run(call: ReturnType<Api['login']>, after: () => void): void {
    this.busy.set(true);
    this.error.set(null);
    call.subscribe({
      next: (s) => { this.busy.set(false); this.show.set(false); after(); this.go(s); },
      error: (e) => {
        this.busy.set(false);
        const p = problem(e);
        if (p.code === 'sign_in_again' || p.code === 'locked') this.step.set('password');
        this.code = '';
        this.error.set(message(p.code));
      },
    });
  }

  private go(s: AuthState): void {
    if (s.signed_in) {
      this.session.load().subscribe(() => location.assign('/'));
      return;
    }
    this.emailHint.set(s.email ?? null);
    const next = s.next ?? 'password';
    this.step.set(next);
    if (next === 'mfa_setup' && !this.secret()) {
      this.api.mfaSetup().subscribe({
        next: (m) => {
          this.secret.set(m.secret.replace(/(.{4})/g, '$1 ').trim());
          QRCode.toDataURL(m.uri, { margin: 1, width: 196, errorCorrectionLevel: 'M' }).then((url) => this.qr.set(url));
        },
        error: (e) => this.error.set(message(problem(e).code)),
      });
    }
  }
}
