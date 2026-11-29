import { Routes } from '@angular/router';
import { onlyFor, signedIn } from './core/session';
import { ApprovalsPage } from './pages/approvals';
import { AuditPage } from './pages/audit';
import { BranchesPage } from './pages/branches';
import { ChartPage } from './pages/chart';
import { HomePage } from './pages/home';
import { EntryPage, JournalPage, NewJournalPage } from './pages/journal';
import { ResetPasswordPage } from './pages/reset-password';
import { SignInPage } from './pages/sign-in';
import { StaffPage } from './pages/staff';
import { TrialBalancePage } from './pages/trial-balance';

export const routes: Routes = [
  { path: 'sign-in', component: SignInPage },
  { path: 'reset-password', component: ResetPasswordPage },
  { path: '', component: HomePage, canActivate: [signedIn] },
  { path: 'approvals', component: ApprovalsPage, canActivate: [signedIn] },
  { path: 'journal', component: JournalPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'journal/new', component: NewJournalPage, canActivate: [signedIn, onlyFor('FINANCE')] },
  { path: 'journal/:ref', component: EntryPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'trial-balance', component: TrialBalancePage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'chart', component: ChartPage, canActivate: [signedIn] },
  { path: 'staff', component: StaffPage, canActivate: [signedIn, onlyFor('ADMIN')] },
  { path: 'branches', component: BranchesPage, canActivate: [signedIn, onlyFor('ADMIN')] },
  { path: 'audit', component: AuditPage, canActivate: [signedIn, onlyFor('ADMIN', 'AUDITOR')] },
  { path: '**', redirectTo: '' },
];
