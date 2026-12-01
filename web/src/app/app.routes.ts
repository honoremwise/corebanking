import { Routes } from '@angular/router';
import { allowed, signedIn } from './core/session';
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
import { RolesPage } from './pages/roles';
import { RoutesPage } from './pages/routes';
import { TrialBalancePage } from './pages/trial-balance';


export const routes: Routes = [
  { path: 'sign-in', component: SignInPage },
  { path: 'reset-password', component: ResetPasswordPage },
  { path: '', component: HomePage, canActivate: [signedIn] },
  { path: 'approvals', component: ApprovalsPage, canActivate: [signedIn] },
  { path: 'customers', component: CustomersPage, canActivate: [signedIn, allowed('customer.view')] },
  { path: 'customers/new', component: NewCustomerPage, canActivate: [signedIn, allowed('customer.open')] },
  { path: 'customers/:id/change', component: NewCustomerPage, canActivate: [signedIn, allowed('customer.change')] },
  { path: 'customers/:id', component: CustomerPage, canActivate: [signedIn, allowed('customer.view')] },
  { path: 'customers/:customer/open-account', component: OpenAccountPage, canActivate: [signedIn, allowed('account.open')] },
  { path: 'accounts', component: AccountsPage, canActivate: [signedIn, allowed('account.view')] },
  { path: 'accounts/:id', component: AccountPage, canActivate: [signedIn, allowed('account.view')] },
  { path: 'loans', component: LoansPage, canActivate: [signedIn, allowed('loan.view')] },
  { path: 'loans/:id', component: LoanPage, canActivate: [signedIn, allowed('loan.view')] },
  { path: 'overdrafts', component: OverdraftsPage, canActivate: [signedIn, allowed('overdraft.view', 'limits.change')] },
  { path: 'currencies', component: CurrenciesPage, canActivate: [signedIn] },
  { path: 'cheques', component: ChequesPage, canActivate: [signedIn, allowed('cheque.present', 'cheque.returned.view')] },
  { path: 'returns', component: ReturnsPage, canActivate: [signedIn, allowed('returns.view')] },
  { path: 'compliance', component: CompliancePage, canActivate: [signedIn, allowed('aml.view', 'kyc.queue.view')] },
  { path: 'products', component: ProductsPage, canActivate: [signedIn] },
  { path: 'teller', component: TellerPage, canActivate: [signedIn, allowed('teller.view')] },
  { path: 'reports', component: ReportsPage, canActivate: [signedIn, allowed('report.financial', 'report.withholding_tax')] },
  { path: 'journal', component: JournalPage, canActivate: [signedIn, allowed('journal.view')] },
  { path: 'journal/new', component: NewJournalPage, canActivate: [signedIn, allowed('journal.post')] },
  { path: 'journal/:ref', component: EntryPage, canActivate: [signedIn, allowed('journal.view')] },
  { path: 'trial-balance', component: TrialBalancePage, canActivate: [signedIn, allowed('report.financial')] },
  { path: 'chart', component: ChartPage, canActivate: [signedIn] },
  { path: 'close-of-business', component: CalendarPage, canActivate: [signedIn, allowed('calendar.view')] },
  { path: 'staff', component: StaffPage, canActivate: [signedIn, allowed('staff.manage')] },
  { path: 'roles', component: RolesPage, canActivate: [signedIn, allowed('role.manage', 'audit.view')] },
  { path: 'approval-routes', component: RoutesPage, canActivate: [signedIn, allowed('approval.routes.manage', 'audit.view')] },
  { path: 'branches', component: BranchesPage, canActivate: [signedIn, allowed('branch.manage')] },
  { path: 'audit', component: AuditPage, canActivate: [signedIn, allowed('audit.view')] },
  { path: '**', redirectTo: '' },
];
