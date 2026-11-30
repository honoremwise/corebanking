import { Injectable, computed, inject, signal } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { Observable, catchError, map, of, tap } from 'rxjs';
import { Api, Me } from './api';

/** Who is signed in and what their roles allow; loaded once, refreshed after changes to the business date. */
@Injectable({ providedIn: 'root' })
export class Session {
  private api = inject(Api);
  readonly me = signal<Me | null>(null);
  readonly permissions = computed(() => new Set(this.me()?.permissions ?? []));

  /** True when the person holds any of these permissions. */
  can(...permissions: string[]): boolean {
    const mine = this.permissions();
    return permissions.some((p) => mine.has(p));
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

/** Only people holding one of these permissions; others go home. */
export function allowed(...permissions: string[]): CanActivateFn {
  return () => {
    const session = inject(Session);
    const router = inject(Router);
    const check = (me: Me | null) => (me && permissions.some((p) => (me.permissions ?? []).includes(p)) ? true : router.createUrlTree(['/']));
    return session.me() ? check(session.me()) : session.load().pipe(map(check));
  };
}
