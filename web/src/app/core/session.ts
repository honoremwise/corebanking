import { Injectable, computed, inject, signal } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { Observable, catchError, map, of, tap } from 'rxjs';
import { Api, Me, Role } from './api';

/** Who is signed in; loaded once, refreshed after changes to the business date. */
@Injectable({ providedIn: 'root' })
export class Session {
  private api = inject(Api);
  readonly me = signal<Me | null>(null);
  readonly roles = computed(() => new Set(this.me()?.roles ?? []));

  has(...roles: Role[]): boolean {
    const mine = this.roles();
    return roles.some((r) => mine.has(r));
  }

  load(): Observable<Me | null> {
    return this.api.me().pipe(tap((me) => this.me.set(me)), catchError(() => of(null)));
  }
}

/** Signed-in staff only; others go to the sign-in page. */
export const signedIn: CanActivateFn = () => {
  const session = inject(Session);
  const router = inject(Router);
  if (session.me()) return true;
  return session.load().pipe(map((me) => (me ? true : router.createUrlTree(['/sign-in']))));
};

/** Only these roles; others go home. */
export function onlyFor(...roles: Role[]): CanActivateFn {
  return () => {
    const session = inject(Session);
    const router = inject(Router);
    const check = (me: Me | null) => (me && roles.some((r) => me.roles.includes(r)) ? true : router.createUrlTree(['/']));
    return session.me() ? check(session.me()) : session.load().pipe(map(check));
  };
}
