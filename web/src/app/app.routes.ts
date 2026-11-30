import { Routes } from '@angular/router';
import { Role } from './core/api';
import { onlyFor, signedIn } from './core/session';
import { AccountPage, AccountsPage, OpenAccountPage } from './pages/accounts';
import { ApprovalsPage } from './pages/approvals';
import { AuditPage } from './pages/audit';
import { BranchesPage } from './pages/branches';
import { CalendarPage } from './pages/calendar';
import { ChartPage } from './pages/chart';
import { CustomerPage, CustomersPage, NewCustomerPage } from './pages/customers';
import { HomePage } from './pages/home';
import { LoanPage, LoansPage } from './pages/loans';
import { OverdraftsPage } from './pages/overdrafts';
import { CurrenciesPage } from './pages/currencies';
import { CompliancePage } from './pages/compliance';
import { ReturnsPage } from './pages/returns';
import { ChequesPage } from './pages/cheques';
import { ProductsPage } from './pages/products';
import { ReportsPage } from './pages/reports';
import { TellerPage } from './pages/teller';
import { EntryPage, JournalPage, NewJournalPage } from './pages/journal';
import { ResetPasswordPage } from './pages/reset-password';
import { SignInPage } from './pages/sign-in';
import { StaffPage } from './pages/staff';
import { TrialBalancePage } from './pages/trial-balance';

const CUSTOMER_READERS: Role[] = ['CUSTOMER_SERVICE', 'COMPLIANCE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', 'CREDIT_OFFICER', 'CREDIT_MANAGER', 'AUDITOR'];

const ACCOUNT_READERS: Role[] = [...CUSTOMER_READERS, 'FINANCE'];

export const routes: Routes = [
  { path: 'sign-in', component: SignInPage },
  { path: 'reset-password', component: ResetPasswordPage },
  { path: '', component: HomePage, canActivate: [signedIn] },
  { path: 'approvals', component: ApprovalsPage, canActivate: [signedIn] },
  { path: 'customers', component: CustomersPage, canActivate: [signedIn, onlyFor(...CUSTOMER_READERS)] },
  { path: 'customers/new', component: NewCustomerPage, canActivate: [signedIn, onlyFor('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')] },
  { path: 'customers/:id/change', component: NewCustomerPage, canActivate: [signedIn, onlyFor('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')] },
  { path: 'customers/:id', component: CustomerPage, canActivate: [signedIn, onlyFor(...CUSTOMER_READERS)] },
  { path: 'customers/:customer/open-account', component: OpenAccountPage, canActivate: [signedIn, onlyFor('CUSTOMER_SERVICE', 'BRANCH_MANAGER')] },
  { path: 'accounts', component: AccountsPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'accounts/:id', component: AccountPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'loans', component: LoansPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'loans/:id', component: LoanPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'overdrafts', component: OverdraftsPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'currencies', component: CurrenciesPage, canActivate: [signedIn] },
  { path: 'cheques', component: ChequesPage, canActivate: [signedIn, onlyFor(...ACCOUNT_READERS)] },
  { path: 'returns', component: ReturnsPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR', 'COMPLIANCE', 'CREDIT_MANAGER')] },
  { path: 'compliance', component: CompliancePage, canActivate: [signedIn, onlyFor('COMPLIANCE', 'AUDITOR')] },
  { path: 'products', component: ProductsPage, canActivate: [signedIn] },
  { path: 'teller', component: TellerPage, canActivate: [signedIn, onlyFor('TELLER', 'HEAD_TELLER', 'BRANCH_MANAGER', 'AUDITOR')] },
  { path: 'reports', component: ReportsPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'journal', component: JournalPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'journal/new', component: NewJournalPage, canActivate: [signedIn, onlyFor('FINANCE')] },
  { path: 'journal/:ref', component: EntryPage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'trial-balance', component: TrialBalancePage, canActivate: [signedIn, onlyFor('FINANCE', 'AUDITOR')] },
  { path: 'chart', component: ChartPage, canActivate: [signedIn] },
  { path: 'close-of-business', component: CalendarPage, canActivate: [signedIn, onlyFor('OPERATIONS', 'FINANCE', 'AUDITOR', 'ADMIN')] },
  { path: 'staff', component: StaffPage, canActivate: [signedIn, onlyFor('ADMIN')] },
  { path: 'branches', component: BranchesPage, canActivate: [signedIn, onlyFor('ADMIN')] },
  { path: 'audit', component: AuditPage, canActivate: [signedIn, onlyFor('ADMIN', 'AUDITOR')] },
  { path: '**', redirectTo: '' },
];
