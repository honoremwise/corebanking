import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import QRCode from 'qrcode';
import { Api, AuthState, problem } from '../core/api';
import { Session } from '../core/session';
import { message } from '../core/text';

type Step = 'password' | 'change_password' | 'mfa_setup' | 'mfa';

/** Password, then (first time) a new password and an authenticator app, then the app's six-digit code. */
@Component({
  selector: 'cb-sign-in',
  imports: [FormsModule],
  template: `
    <div class="signin">
      <div class="card">
        <div class="mark">
          <svg width="28" height="28" viewBox="0 0 32 32" aria-hidden="true"><rect width="32" height="32" rx="7" fill="#0E3B3C"/><path d="M8 11h16M8 16h16M8 21h16" stroke="#C9A24A" stroke-width="2.4" stroke-linecap="round"/></svg>
          Core banking
        </div>
        @if (error()) { <p class="alert error" role="alert">{{ error() }}</p> }

        @switch (step()) {
          @case ('password') {
            <h1>Sign in</h1>
            <p class="muted small">Staff only. Every sign-in is recorded.</p>
            <form (ngSubmit)="login()">
              <label>Username<input name="username" [(ngModel)]="username" autocomplete="username" required autofocus></label>
              <label>Password<input name="password" type="password" [(ngModel)]="password" autocomplete="current-password" required></label>
              <button class="btn" type="submit" [disabled]="busy() || !username || !password">Continue</button>
            </form>
          }
          @case ('change_password') {
            <h1>Choose your password</h1>
            <p class="muted small">Replace the one-time password you were given. At least 12 characters; a short sentence works well.</p>
            <form (ngSubmit)="changePassword()">
              <label>New password<input name="new" type="password" [(ngModel)]="newPassword" autocomplete="new-password" required minlength="12"></label>
              <label>Again<input name="again" type="password" [(ngModel)]="again" autocomplete="new-password" required></label>
              <button class="btn" type="submit" [disabled]="busy() || newPassword.length < 12">Save password</button>
            </form>
          }
          @case ('mfa_setup') {
            <h1>Set up your authenticator</h1>
            <p class="muted small">Scan this code with an authenticator app on your phone (Google Authenticator, Microsoft Authenticator, Authy…), then type the six-digit code it shows.</p>
            @if (qr()) { <img class="qr" [src]="qr()" alt="QR code to scan with your authenticator app"> }
            @if (secret()) { <p class="small muted">Or type this key in the app:</p><p class="secret ref">{{ secret() }}</p> }
            <form (ngSubmit)="verify()">
              <label>Six-digit code<input class="code" name="code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required></label>
              <button class="btn" type="submit" [disabled]="busy() || code.length !== 6">Confirm</button>
            </form>
          }
          @case ('mfa') {
            <h1>Authenticator code</h1>
            <p class="muted small">Type the six-digit code your authenticator app shows for this bank.</p>
            <form (ngSubmit)="verify()">
              <label>Six-digit code<input class="code" name="code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required autofocus></label>
              <button class="btn" type="submit" [disabled]="busy() || code.length !== 6">Sign in</button>
            </form>
          }
        }
      </div>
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

  changePassword(): void {
    if (this.newPassword !== this.again) {
      this.error.set(message('passwords_differ'));
      return;
    }
    this.run(this.api.changePassword(this.newPassword), () => { this.newPassword = ''; this.again = ''; });
  }

  verify(): void {
    this.run(this.api.mfa(this.code.trim()), () => { this.code = ''; });
  }

  private run(call: ReturnType<Api['login']>, after: () => void): void {
    this.busy.set(true);
    this.error.set(null);
    call.subscribe({
      next: (s) => { this.busy.set(false); after(); this.go(s); },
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
