package rw.corebanking.security;

import static rw.corebanking.security.Role.ADMIN;
import static rw.corebanking.security.Role.AUDITOR;
import static rw.corebanking.security.Role.BRANCH_MANAGER;
import static rw.corebanking.security.Role.COMPLIANCE;
import static rw.corebanking.security.Role.CREDIT_MANAGER;
import static rw.corebanking.security.Role.CREDIT_OFFICER;
import static rw.corebanking.security.Role.CUSTOMER_SERVICE;
import static rw.corebanking.security.Role.FINANCE;
import static rw.corebanking.security.Role.HEAD_TELLER;
import static rw.corebanking.security.Role.OPERATIONS;
import static rw.corebanking.security.Role.TELLER;

import java.util.List;
import java.util.Set;

/**
 * Everything a member of staff can be allowed to do, one permission each. Roles are sets of permissions; a person's
 * roles give them the union. Each approval kind is a permission too ({@code approve.<KIND>}, from the approval
 * handlers). The roles listed with a permission are the built-in roles that get it when it first appears; after that
 * administrators change roles freely (with a second administrator's approval).
 *
 * <p>Kinds keep duties apart: a person whose roles give ADMIN permissions (staff, roles, branches) may hold nothing
 * that changes business data or approves it, and whoever reads the audit log may not either, unless they are an
 * administrator (who changes nothing with money).
 */
public final class Permission {

    public enum Kind { VIEW, ACT, APPROVE, ADMIN }

    public record Def(String code, String group, String label, Kind kind, Set<Role> defaults) {}

    private Permission() {}

    private static final Role[] READ_ACCOUNTS = {CUSTOMER_SERVICE, COMPLIANCE, BRANCH_MANAGER, TELLER, HEAD_TELLER, CREDIT_OFFICER,
            CREDIT_MANAGER, AUDITOR, FINANCE};
    private static final Role[] READ_CUSTOMERS = {CUSTOMER_SERVICE, COMPLIANCE, BRANCH_MANAGER, TELLER, HEAD_TELLER, CREDIT_OFFICER,
            CREDIT_MANAGER, AUDITOR};
    private static final Role[] SERVICE = {CUSTOMER_SERVICE, BRANCH_MANAGER};
    private static final Role[] SERVICE_COMPLIANCE = {CUSTOMER_SERVICE, BRANCH_MANAGER, COMPLIANCE};
    private static final Role[] MOVERS = {CUSTOMER_SERVICE, BRANCH_MANAGER, TELLER, HEAD_TELLER};
    private static final Role[] CREDIT_READERS = {CREDIT_OFFICER, CREDIT_MANAGER, BRANCH_MANAGER, CUSTOMER_SERVICE, COMPLIANCE, AUDITOR, FINANCE};

    private static Def d(String code, String group, String label, Kind kind, Role... roles) {
        return new Def(code, group, label, kind, Set.of(roles));
    }

    public static final List<Def> ALL = List.of(
            d("customer.view", "Customers", "See customers, their documents and KYC", Kind.VIEW, READ_CUSTOMERS),
            d("customer.open", "Customers", "Open customers (compliance approves)", Kind.ACT, SERVICE_COMPLIANCE),
            d("customer.change", "Customers", "Ask for changes to a customer", Kind.ACT, SERVICE_COMPLIANCE),
            d("customer.document.add", "Customers", "Upload customer documents", Kind.ACT, SERVICE_COMPLIANCE),
            d("customer.tax_exemption", "Customers", "Ask for a withholding tax exemption", Kind.ACT, CUSTOMER_SERVICE, COMPLIANCE),
            d("customer.exposure.view", "Customers", "See what a customer has borrowed", Kind.VIEW, CREDIT_READERS),

            d("account.view", "Accounts", "See accounts and statements", Kind.VIEW, READ_ACCOUNTS),
            d("account.open", "Accounts", "Open accounts and fixed deposits", Kind.ACT, SERVICE),
            d("account.transfer", "Accounts", "Transfer between accounts", Kind.ACT, MOVERS),
            d("account.hold.place", "Accounts", "Place holds", Kind.ACT, SERVICE_COMPLIANCE),
            d("account.hold.release", "Accounts", "Ask to release holds", Kind.ACT, SERVICE_COMPLIANCE),
            d("account.restrict", "Accounts", "Ask for posting restrictions", Kind.ACT, SERVICE_COMPLIANCE),
            d("account.reactivate", "Accounts", "Ask to reactivate dormant accounts", Kind.ACT, SERVICE),
            d("account.close", "Accounts", "Ask to close accounts", Kind.ACT, SERVICE),
            d("account.reverse", "Accounts", "Ask to reverse account entries", Kind.ACT, SERVICE),

            d("cheque.view", "Cheques", "See an account's cheques", Kind.VIEW, READ_ACCOUNTS),
            d("cheque.book.issue", "Cheques", "Issue cheque books", Kind.ACT, SERVICE),
            d("cheque.stop", "Cheques", "Stop cheques", Kind.ACT, SERVICE),
            d("cheque.stop.lift", "Cheques", "Ask to lift a cheque stop", Kind.ACT, SERVICE),
            d("cheque.present", "Cheques", "Pay cheques presented", Kind.ACT, MOVERS),
            d("cheque.returned.view", "Cheques", "See returned cheques", Kind.VIEW, BRANCH_MANAGER, COMPLIANCE, AUDITOR, FINANCE, CREDIT_MANAGER),

            d("standing_order.view", "Standing orders", "See standing orders", Kind.VIEW, READ_ACCOUNTS),
            d("standing_order.create", "Standing orders", "Record standing orders", Kind.ACT, SERVICE),
            d("standing_order.cancel", "Standing orders", "Cancel standing orders", Kind.ACT, SERVICE),

            d("fx.exchange", "Currencies", "Exchange between currencies", Kind.ACT, MOVERS),
            d("fx.rates.enter", "Currencies", "Enter exchange rates", Kind.ACT, FINANCE),

            d("overdraft.view", "Credit", "See overdrafts", Kind.VIEW, CREDIT_READERS),
            d("overdraft.request", "Credit", "Ask for overdrafts", Kind.ACT, CREDIT_OFFICER),
            d("loan.view", "Credit", "See loans, loan products and the portfolio", Kind.VIEW, CREDIT_OFFICER, CREDIT_MANAGER, BRANCH_MANAGER,
                    CUSTOMER_SERVICE, TELLER, HEAD_TELLER, COMPLIANCE, AUDITOR, FINANCE),
            d("loan.apply", "Credit", "Apply for loans", Kind.ACT, CREDIT_OFFICER),
            d("loan.repay", "Credit", "Take loan repayments", Kind.ACT, CREDIT_OFFICER, CUSTOMER_SERVICE, TELLER, HEAD_TELLER, BRANCH_MANAGER),
            d("loan.write_off", "Credit", "Ask to write off loans", Kind.ACT, CREDIT_MANAGER),
            d("loan.collateral", "Credit", "Record loan collateral and guarantors, ask to release them", Kind.ACT, CREDIT_OFFICER),
            d("loan.restructure", "Credit", "Ask to restructure loans", Kind.ACT, CREDIT_OFFICER),
            d("loan.product.manage", "Credit", "Set up loan products", Kind.ACT, FINANCE),
            d("loan.classes.change", "Credit", "Change loan classes and provision rates", Kind.ACT, FINANCE),

            d("product.manage", "Products", "Set up deposit products", Kind.ACT, FINANCE),
            d("charge.manage", "Products", "Set up charges", Kind.ACT, FINANCE),
            d("limits.change", "Products", "Change the bank's limits and tax rate", Kind.ACT, FINANCE),

            d("gl.manage", "Ledger", "Change the chart of accounts", Kind.ACT, FINANCE),
            d("journal.view", "Ledger", "See the journal", Kind.VIEW, FINANCE, AUDITOR),
            d("journal.post", "Ledger", "Ask for manual journals", Kind.ACT, FINANCE),
            d("journal.reverse", "Ledger", "Ask to reverse journal entries", Kind.ACT, FINANCE),
            d("report.financial", "Reports", "Trial balance, balance sheet, income statement, reconciliation", Kind.VIEW, FINANCE, AUDITOR),
            d("report.withholding_tax", "Reports", "Withholding tax report", Kind.VIEW, FINANCE, AUDITOR),
            d("returns.view", "Reports", "BNR returns", Kind.VIEW, FINANCE, AUDITOR, COMPLIANCE, CREDIT_MANAGER),

            d("teller.view", "Cash", "See the teller desk, vault and tills", Kind.VIEW, TELLER, HEAD_TELLER, BRANCH_MANAGER, AUDITOR),
            d("teller.till", "Cash", "Open and close a till", Kind.ACT, TELLER, HEAD_TELLER),
            d("teller.cash", "Cash", "Take cash deposits and pay withdrawals", Kind.ACT, TELLER, HEAD_TELLER),
            d("teller.vault", "Cash", "Move vault cash", Kind.ACT, HEAD_TELLER),

            d("calendar.view", "Calendar", "See the calendar and close of business", Kind.VIEW, OPERATIONS, FINANCE, AUDITOR, ADMIN),
            d("cob.run", "Calendar", "Run close of business", Kind.ACT, OPERATIONS),
            d("cob.test_mode", "Calendar", "Move the processing date (test mode)", Kind.ACT, OPERATIONS),
            d("calendar.settings", "Calendar", "Ask to change the working week and date limits", Kind.ACT, OPERATIONS),
            d("calendar.days", "Calendar", "Ask to add or remove holidays", Kind.ACT, OPERATIONS),

            d("aml.view", "Compliance", "See AML rules, alerts and the cash report", Kind.VIEW, COMPLIANCE, AUDITOR),
            d("aml.rules.change", "Compliance", "Ask to change AML rules", Kind.ACT, COMPLIANCE),
            d("aml.decide", "Compliance", "Decide AML alerts", Kind.ACT, COMPLIANCE),
            d("watchlist.manage", "Compliance", "Keep the watch list and screen customers against it", Kind.ACT, COMPLIANCE),
            d("kyc.queue.view", "Compliance", "See KYC reviews due", Kind.VIEW, COMPLIANCE, AUDITOR, CUSTOMER_SERVICE, BRANCH_MANAGER),
            d("kyc.review", "Compliance", "Record KYC reviews", Kind.ACT, COMPLIANCE),

            d("staff.manage", "Administration", "Manage staff", Kind.ADMIN, ADMIN),
            d("branch.manage", "Administration", "Manage branches", Kind.ADMIN, ADMIN),
            d("role.manage", "Administration", "Ask to create and change roles", Kind.ADMIN, ADMIN),
            d("approval.routes.manage", "Administration", "Ask to set approval routes (who submits, who approves at each level)", Kind.ADMIN, ADMIN),
            d("audit.view", "Administration", "Read the audit log", Kind.VIEW, ADMIN, AUDITOR));

    public static final String APPROVE = "approve.";
}
