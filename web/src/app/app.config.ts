import { ApplicationConfig, provideZonelessChangeDetection } from '@angular/core';
import { provideHttpClient, withInterceptors, withXsrfConfiguration } from '@angular/common/http';
import { provideRouter, withComponentInputBinding } from '@angular/router';
import { routes } from './app.routes';
import { signedOutInterceptor } from './core/api';

export const appConfig: ApplicationConfig = {
  providers: [
    provideZonelessChangeDetection(),
    provideRouter(routes, withComponentInputBinding()),
    provideHttpClient(
      withInterceptors([signedOutInterceptor]),
      // The core refuses changes unless this header matches the cb_csrf cookie.
      withXsrfConfiguration({ cookieName: 'cb_csrf', headerName: 'X-CSRF-Token' }),
    ),
  ],
};
