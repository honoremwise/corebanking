package rw.corebanking.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.common.ApiException;
import rw.corebanking.customer.CustomerService;
import rw.corebanking.customer.CustomerService.CustomerIn;
import rw.corebanking.customer.CustomerService.OwnerIn;
import rw.corebanking.gl.GlAccounts;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;
import rw.corebanking.staff.StaffService;

/**
 * Commands run from the server, never over the network.
 *
 * <pre>
 * migrate                                                       brings the database up to date (needs CORE_DB_OWNER_PASSWORD)
 * create-admin --username=jdoe --name="Jane Doe" [--email=...]   asks for the password (typed twice)
 * seed-demo                                                     asks for one password for the demo staff
 * reset-demo                                                    test mode only: wipes everything, then seed-demo
 * </pre>
 * Without a terminal (e.g. piped), the password is read from the first line of standard input.
 */
@Component
public class Commands {

    private final StaffService staffService;
    private final StaffRepository staff;
    private final NamedParameterJdbcTemplate jdbc;
    private final LedgerService ledger;
    private final GlAccounts accounts;
    private final CustomerService customers;
    private final ApprovalService approvals;
    private final rw.corebanking.account.AccountService accountService;
    private final rw.corebanking.account.AccountLedger accountLedger;
    private final rw.corebanking.loan.LoanService loans;
    private final rw.corebanking.cheque.ChequeService cheques;
    private final rw.corebanking.role.PermissionCatalog catalog;

    public Commands(StaffService staffService, StaffRepository staff, NamedParameterJdbcTemplate jdbc, LedgerService ledger,
                    GlAccounts accounts, CustomerService customers, ApprovalService approvals,
                    rw.corebanking.account.AccountService accountService, rw.corebanking.account.AccountLedger accountLedger,
                    rw.corebanking.loan.LoanService loans, rw.corebanking.cheque.ChequeService cheques,
                    rw.corebanking.role.PermissionCatalog catalog) {
        this.catalog = catalog;
        this.cheques = cheques;
        this.staffService = staffService;
        this.staff = staff;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.accounts = accounts;
        this.customers = customers;
        this.approvals = approvals;
        this.accountService = accountService;
        this.accountLedger = accountLedger;
        this.loans = loans;
    }

    public int run(String[] args) {
        Map<String, String> options = options(args);
        try {
            return switch (args[0]) {
                case "migrate" -> {
                    System.out.println("Database up to date.");  // Flyway ran while the command started
                    yield 0;
                }
                case "create-admin" -> createAdmin(options);
                case "seed-demo", "reset-demo" -> seedDemo();
                default -> 2;
            };
        } catch (ApiException e) {
            System.err.println("Refused: " + e.code() + (e.field() == null ? "" : " (" + e.field() + ")"));
            return 1;
        }
    }

    private int createAdmin(Map<String, String> options) {
        String username = options.get("username");
        String name = options.get("name");
        if (username == null || name == null) {
            System.err.println("Usage: create-admin --username=jdoe --name=\"Jane Doe\" [--email=jane@bank.rw]");
            return 2;
        }
        String password = password("Password for " + username + " (12 characters or more): ");
        catalog.seed();
        Staff s = staffService.create(username, name, options.get("email"), null, Set.of("ADMIN"), password, false, "command line");
        System.out.println("Administrator " + s.username() + " created. They register an authenticator app at their first sign-in.");
        return 0;
    }

    private static final List<String[]> BRANCHES = List.of(
            new String[] {"HQ", "Head Office, Kigali"}, new String[] {"REM", "Remera branch"}, new String[] {"MUS", "Musanze branch"});

    private static final List<Object[]> DEMO_STAFF = List.of(
            new Object[] {"finance.maker", "Aline Uwase (finance, demo)", Set.of("FINANCE")},
            new Object[] {"finance.checker", "Eric Nkurunziza (finance, demo)", Set.of("FINANCE")},
            new Object[] {"operations", "Diane Mukamana (operations, demo)", Set.of("OPERATIONS")},
            new Object[] {"auditor", "Jean Habimana (internal audit, demo)", Set.of("AUDITOR")},
            new Object[] {"customer.service", "Grace Ingabire (customer service, demo)", Set.of("CUSTOMER_SERVICE")},
            new Object[] {"compliance", "Patrick Mugisha (compliance, demo)", Set.of("COMPLIANCE")},
            new Object[] {"branch.manager", "Claude Habineza (branch manager, demo)", Set.of("BRANCH_MANAGER")},
            new Object[] {"head.teller", "Solange Uwimana (head teller, demo)", Set.of("HEAD_TELLER")},
            new Object[] {"teller", "Kevin Ndayishimiye (teller, demo)", Set.of("TELLER")},
            new Object[] {"credit.officer", "Yvonne Umutoni (credit officer, demo)", Set.of("CREDIT_OFFICER")},
            new Object[] {"credit.manager", "Olivier Niyonzima (credit manager, demo)", Set.of("CREDIT_MANAGER")});

    /** Made-up branches, staff and opening balances, for a demonstration. Run again, it adds what is missing. */
    @SuppressWarnings("unchecked")
    private int seedDemo() {
        catalog.seed();   // commands run before the application is ready: give the built-in roles their permissions first
        Map<String, UUID> branches = new HashMap<>();
        for (String[] b : BRANCHES) {
            jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, :name) ON CONFLICT (code) DO NOTHING",
                    new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("code", b[0]).addValue("name", b[1]));
            branches.put(b[0], jdbc.queryForObject("SELECT id FROM branches WHERE code = :c", Map.of("c", b[0]), UUID.class));
        }
        boolean missing = DEMO_STAFF.stream().anyMatch(d -> staff.byUsername((String) d[0]).isEmpty());
        String password = missing ? password("One password for the demo staff (12 characters or more): ") : null;
        for (Object[] d : DEMO_STAFF) {
            if (staff.byUsername((String) d[0]).isEmpty()) {
                staffService.create((String) d[0], (String) d[1], d[0] + "@demo-bank.rw", branches.get("HQ"), (Set<String>) d[2], password, false, "seed-demo");
                System.out.println("Demo staff: " + d[0]);
            }
            // Made-up addresses, so "Forgot your password?" can be tried (the demo sends email to Mailpit).
            jdbc.update("UPDATE staff SET email = :email WHERE username = :u AND email IS NULL",
                    new MapSqlParameterSource().addValue("u", d[0]).addValue("email", d[0] + "@demo-bank.rw"));
        }
        Integer entries = jdbc.queryForObject("SELECT count(*) FROM journal_entries", Map.of(), Integer.class);
        if (entries != null && entries == 0) {
            UUID maker = staff.byUsername("finance.maker").orElseThrow().id();
            UUID checker = staff.byUsername("finance.checker").orElseThrow().id();
            ledger.post(new LedgerService.Posting("Opening balances (made up, demo)", "OPENING", null, branches.get("HQ"), maker, checker, null,
                    List.of(line("1100", "18000000000", null), line("1010", "1500000000", null), line("1300", "6000000000", null),
                            line("1500", "2500000000", null), line("3010", null, "20000000000"), line("3020", null, "8000000000"))));
            System.out.println("Demo opening balances posted.");
        }
        int holidays = seedHolidays();
        if (holidays > 0) {
            System.out.println("Rwanda's public holidays: " + holidays + " days (add Eid al-Fitr and Eid al-Adha when announced).");
        }
        int opened = seedCustomers();
        if (opened > 0) {
            System.out.println("Demo customers: " + opened + " (some approved by compliance, some waiting).");
        }
        int products = seedProducts();
        if (products > 0) {
            System.out.println("Demo products: " + products + " (current, savings, 12-month deposit) and their charges.");
        }
        int accounts = seedAccounts();
        if (accounts > 0) {
            System.out.println("Demo accounts: " + accounts + ", with opening deposits.");
        }
        int lent = seedLoans();
        if (lent > 0) {
            System.out.println("Demo loans: 3 loan products, " + lent + " loans (disbursed, collected at close of business) and an overdraft.");
        }
        int extras = seedExtras();
        if (extras > 0) {
            System.out.println("Demo exchange rates (USD, EUR, GBP, KES), a dollar current account product, a standing order and a cheque book.");
        }
        System.out.println("Demo bank ready.");
        return 0;
    }

    /**
     * Rwanda's official public holidays (Presidential Order 54/01 of 24/02/2017) for this year and next: the fixed
     * dates, Good Friday, Easter Monday and Umuganura (first Friday of August). The Eids are announced each year, and
     * holidays on a weekend move to the next working day: the bank adds those. Only when the calendar has no days yet.
     */
    public int seedHolidays() {
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM calendar_days", Map.of(), Integer.class);
        if (existing == null || existing > 0) {
            return 0;
        }
        int year = LocalDate.now().getYear();
        int n = 0;
        for (int y = year; y <= year + 1; y++) {
            LocalDate easter = easter(y);
            LocalDate umuganura = LocalDate.of(y, 8, 1);
            while (umuganura.getDayOfWeek() != java.time.DayOfWeek.FRIDAY) {
                umuganura = umuganura.plusDays(1);
            }
            Object[][] days = {
                    {LocalDate.of(y, 1, 1), "New Year's Day"}, {LocalDate.of(y, 1, 2), "New Year holiday"},
                    {LocalDate.of(y, 2, 1), "National Heroes' Day"}, {easter.minusDays(2), "Good Friday"},
                    {easter.plusDays(1), "Easter Monday"}, {LocalDate.of(y, 4, 7), "Genocide against the Tutsi Memorial Day"},
                    {LocalDate.of(y, 5, 1), "Labour Day"}, {LocalDate.of(y, 7, 1), "Independence Day"},
                    {LocalDate.of(y, 7, 4), "Liberation Day"}, {umuganura, "Umuganura Day"},
                    {LocalDate.of(y, 8, 15), "Assumption Day"}, {LocalDate.of(y, 12, 25), "Christmas Day"},
                    {LocalDate.of(y, 12, 26), "Boxing Day"}};
            for (Object[] d : days) {
                n += jdbc.update("INSERT INTO calendar_days (day, kind, name) VALUES (:d, 'HOLIDAY', :name) ON CONFLICT DO NOTHING",
                        new MapSqlParameterSource().addValue("d", d[0]).addValue("name", d[1]));
            }
        }
        return n;
    }

    /** Demo charges and products, as if set up and approved by finance. Only when there are no products yet. */
    public int seedProducts() {
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM products", Map.of(), Integer.class);
        if (existing == null || existing > 0) {
            return 0;
        }
        Object[][] charges = {
                {"TRF-FEE", "Transfer fee", "TRANSACTION", "TRANSFER_OUT", "500", "0", null, null},
                {"WDL-FEE", "Cash withdrawal fee", "TRANSACTION", "WITHDRAWAL", "0", "0.5", "300", "5000"},
                {"MAINT", "Monthly maintenance fee", "MONTHLY", null, "1000", "0", null, null}};
        for (Object[] c : charges) {
            jdbc.update("""
                    INSERT INTO charges (id, code, name, kind, event, flat_amount, percent, min_amount, max_amount, income_gl_id)
                    VALUES (:id, :code, :name, :kind, :event, :flat, :pct, :min, :max, (SELECT id FROM gl_accounts WHERE code = '4100'))
                    """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("code", c[0]).addValue("name", c[1])
                    .addValue("kind", c[2]).addValue("event", c[3]).addValue("flat", new BigDecimal((String) c[4])).addValue("pct", new BigDecimal((String) c[5]))
                    .addValue("min", c[6] == null ? null : new BigDecimal((String) c[6])).addValue("max", c[7] == null ? null : new BigDecimal((String) c[7])));
        }
        Object[][] products = {
                {"CUR-STD", "Standard current account", "CURRENT", "2010", null, "0", "MONTHLY", "0", "5000", 365, null, new String[] {"TRF-FEE", "WDL-FEE", "MAINT"}},
                {"SAV-ORD", "Ordinary savings", "SAVINGS", "2020", "5010", "5", "MONTHLY", "5000", "5000", 365, null, new String[] {"WDL-FEE"}},
                {"FD-12M", "12-month fixed deposit", "FIXED_DEPOSIT", "2030", "5010", "9", "AT_MATURITY", "0", "500000", null, 365, new String[] {}}};
        for (Object[] p : products) {
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO products (id, code, name, line, currency, balance_gl_id, interest_gl_id, interest_rate, capitalise, min_balance,
                        min_opening, dormant_after_days, term_days)
                    VALUES (:id, :code, :name, :line, 'RWF', (SELECT id FROM gl_accounts WHERE code = :bgl),
                        (SELECT id FROM gl_accounts WHERE code = :igl), :rate, :cap, :minb, :mino, :dorm, :term)
                    """, new MapSqlParameterSource().addValue("id", id).addValue("code", p[0]).addValue("name", p[1]).addValue("line", p[2])
                    .addValue("bgl", p[3]).addValue("igl", p[4]).addValue("rate", new BigDecimal((String) p[5])).addValue("cap", p[6])
                    .addValue("minb", new BigDecimal((String) p[7])).addValue("mino", new BigDecimal((String) p[8])).addValue("dorm", p[9]).addValue("term", p[10]));
            for (String c : (String[]) p[11]) {
                jdbc.update("INSERT INTO product_charges (product_id, charge_id) SELECT :p, id FROM charges WHERE code = :c",
                        new MapSqlParameterSource().addValue("p", id).addValue("c", c));
            }
        }
        return products.length;
    }

    /**
     * A current and a savings account for each approved demo customer, opened by customer.service and approved by
     * branch.manager, each with an opening deposit received through the National Bank account. Only once.
     */
    public int seedAccounts() {
        Optional<Staff> officer = staff.byUsername("customer.service");
        Optional<Staff> manager = staff.byUsername("branch.manager");
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM accounts", Map.of(), Integer.class);
        Integer demoProducts = jdbc.queryForObject("SELECT count(*) FROM products WHERE code IN ('CUR-STD', 'SAV-ORD') AND status = 'ACTIVE'",
                Map.of(), Integer.class);
        if (officer.isEmpty() || manager.isEmpty() || existing == null || existing > 0 || demoProducts == null || demoProducts < 2) {
            return 0;
        }
        List<UUID> customerIds = jdbc.query("SELECT id FROM customers WHERE status = 'ACTIVE' AND created_by = :o ORDER BY number",
                Map.of("o", officer.get().id()), (rs, i) -> rs.getObject(1, UUID.class));
        UUID bnr = accounts.byCode("1100").orElseThrow().id();
        String[] deposits = {"2500000", "850000", "12000000", "4200000", "300000"};
        int n = 0;
        for (int i = 0; i < customerIds.size(); i++) {
            for (String product : List.of("CUR-STD", "SAV-ORD")) {
                Map<String, Object> opened = accountService.open(new rw.corebanking.account.AccountService.OpenIn(customerIds.get(i), product, null,
                        null, null, null, null), officer.get().principal());
                approvals.approve((UUID) opened.get("approval_id"), manager.get().principal());
                UUID account = (UUID) opened.get("id");
                BigDecimal amount = new BigDecimal(deposits[(i + n) % deposits.length]);
                UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = :id", Map.of("id", account), UUID.class);
                accountLedger.book(new rw.corebanking.account.AccountLedger.Booking("Opening deposit (made up, demo)", "TRF", "TRANSFER", null,
                        branch, officer.get().id(), manager.get().id(), null,
                        List.of(rw.corebanking.account.AccountLedger.Leg.credit(account, amount, null)),
                        List.of(new rw.corebanking.account.AccountLedger.GlLeg(bnr, amount, null, null)), true, null));
                n++;
            }
        }
        return n;
    }

    /**
     * Three loan products (as if approved by finance) and, for the first demo customers with a current account, loans
     * applied for by credit.officer and approved (so disbursed) by credit.manager. Only when there are no loan products.
     */
    public int seedLoans() {
        Optional<Staff> officer = staff.byUsername("credit.officer");
        Optional<Staff> manager = staff.byUsername("credit.manager");
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM loan_products", Map.of(), Integer.class);
        if (officer.isEmpty() || manager.isEmpty() || existing == null || existing > 0) {
            return 0;
        }
        Object[][] products = {
                {"SAL-LN", "Salary loan", "ANNUITY", "16", "100000", "30000000", 6, 60, 0, "2"},
                {"BIZ-LN", "SME business loan", "DECLINING", "18", "500000", "200000000", 3, 36, 1, "1.5"},
                {"AGRI-LN", "Seasonal agriculture loan", "FLAT", "14", "200000", "20000000", 6, 12, 3, "1"}};
        for (Object[] p : products) {
            jdbc.update("""
                    INSERT INTO loan_products (id, code, name, method, interest_rate, min_amount, max_amount, min_term, max_term, grace_months, fee_percent)
                    VALUES (:id, :code, :name, :method, :rate, :min, :max, :minTerm, :maxTerm, :grace, :fee)
                    """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("code", p[0]).addValue("name", p[1])
                    .addValue("method", p[2]).addValue("rate", new BigDecimal((String) p[3])).addValue("min", new BigDecimal((String) p[4]))
                    .addValue("max", new BigDecimal((String) p[5])).addValue("minTerm", p[6]).addValue("maxTerm", p[7]).addValue("grace", p[8])
                    .addValue("fee", new BigDecimal((String) p[9])));
        }
        List<Map<String, Object>> current = jdbc.queryForList("""
                SELECT a.id, a.customer_id FROM accounts a JOIN products p ON p.id = a.product_id
                WHERE p.code = 'CUR-STD' AND a.status = 'ACTIVE' ORDER BY a.number LIMIT 3
                """, Map.of());
        Object[][] demo = {{"SAL-LN", "3000000", 24, "Home improvement", "PERSONAL"}, {"BIZ-LN", "15000000", 12, "Stock for the shop", "TRADE"},
                {"AGRI-LN", "1200000", 9, "Maize season inputs", "AGRICULTURE"}};
        int n = 0;
        for (int i = 0; i < current.size(); i++) {
            Object[] d = demo[i];
            Map<String, Object> applied = loans.apply(new rw.corebanking.loan.LoanService.ApplyIn((UUID) current.get(i).get("customer_id"),
                    (String) d[0], (UUID) current.get(i).get("id"), new BigDecimal((String) d[1]), (Integer) d[2], (String) d[3], (String) d[4]),
                    officer.get().principal());
            approvals.approve((UUID) applied.get("approval_id"), manager.get().principal());
            n++;
        }
        // One overdraft, as if approved by credit.manager: 2,000,000 at 18% for six months.
        jdbc.update("""
                UPDATE accounts SET overdraft_limit = 2000000, overdraft_rate = 18, overdraft_expiry = CAST(:e AS date)
                WHERE id = (SELECT a.id FROM accounts a JOIN products p ON p.id = a.product_id
                            WHERE p.code = 'CUR-STD' AND a.status = 'ACTIVE' ORDER BY a.number OFFSET 3 LIMIT 1)
                """, Map.of("e", LocalDate.now().plusMonths(6)));
        return n;
    }

    /** Exchange rates, a USD product, a standing order and a cheque book, as if entered and approved. Only when there are no rates yet. */
    public int seedExtras() {
        Optional<Staff> maker = staff.byUsername("finance.maker");
        Optional<Staff> checker = staff.byUsername("finance.checker");
        Optional<Staff> officer = staff.byUsername("customer.service");
        Optional<Staff> manager = staff.byUsername("branch.manager");
        Integer rates = jdbc.queryForObject("SELECT count(*) FROM exchange_rates", Map.of(), Integer.class);
        if (maker.isEmpty() || checker.isEmpty() || officer.isEmpty() || manager.isEmpty() || rates == null || rates > 0) {
            return 0;
        }
        LocalDate today = jdbc.queryForObject("SELECT coalesce(max(business_date), current_date) FROM business_dates WHERE status <> 'CLOSED'",
                Map.of(), LocalDate.class);
        Object[][] fx = {{"USD", "1310", "1330", "1350"}, {"EUR", "1420", "1445", "1470"}, {"GBP", "1650", "1680", "1710"}, {"KES", "10.0", "10.3", "10.6"}};
        for (Object[] r : fx) {
            jdbc.update("""
                    INSERT INTO exchange_rates (currency, effective_on, buy, mid, sell, created_by, approved_by) VALUES (:c, :d, :b, :m, :s, :by, :ok)
                    """, new MapSqlParameterSource().addValue("c", r[0]).addValue("d", today).addValue("b", new BigDecimal((String) r[1]))
                    .addValue("m", new BigDecimal((String) r[2])).addValue("s", new BigDecimal((String) r[3])).addValue("by", maker.get().id())
                    .addValue("ok", checker.get().id()));
        }
        jdbc.update("""
                INSERT INTO products (id, code, name, line, currency, balance_gl_id, interest_rate, capitalise, min_balance, min_opening, dormant_after_days)
                SELECT gen_random_uuid(), 'CUR-USD', 'Dollar current account', 'CURRENT', 'USD', id, 0, 'NONE', 0, 0, 365 FROM gl_accounts WHERE code = '2010-USD'
                ON CONFLICT (code) DO NOTHING
                """, Map.of());
        List<Map<String, Object>> pair = jdbc.queryForList("""
                SELECT c.id AS cur, s.id AS sav FROM accounts c JOIN products cp ON cp.id = c.product_id
                JOIN accounts s ON s.customer_id = c.customer_id JOIN products sp ON sp.id = s.product_id
                WHERE cp.code = 'CUR-STD' AND sp.code = 'SAV-ORD' AND c.status = 'ACTIVE' AND s.status = 'ACTIVE' ORDER BY c.number LIMIT 1
                """, Map.of());
        if (!pair.isEmpty()) {
            jdbc.update("""
                    INSERT INTO standing_orders (id, from_account, to_account, amount, frequency, start_date, next_date, narrative, status, created_by, approved_by)
                    VALUES (gen_random_uuid(), :f, :t, 50000, 'MONTHLY', :d, :d, 'Monthly savings (demo)', 'ACTIVE', :by, :ok)
                    """, new MapSqlParameterSource().addValue("f", pair.get(0).get("cur")).addValue("t", pair.get(0).get("sav"))
                    .addValue("d", today.plusDays(1)).addValue("by", officer.get().id()).addValue("ok", manager.get().id()));
            cheques.issueBook((UUID) pair.get(0).get("cur"), 25, officer.get().principal());
        }
        return 1;
    }

    /** Easter Sunday (Gregorian calendar; the anonymous algorithm). */
    static LocalDate easter(int y) {
        int a = y % 19, b = y / 100, c = y % 100, d = b / 4, e = b % 4, f = (b + 8) / 25, g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30, i = c / 4, k = c % 4, l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31, day = (h + l - 7 * m + 114) % 31 + 1;
        return LocalDate.of(y, month, day);
    }

    /**
     * Made-up customers, opened by customer.service through the same checks as the screens, most of them approved by
     * compliance; two are left waiting so the approval can be tried. Only once: not if customer.service has opened any.
     */
    public int seedCustomers() {
        Optional<Staff> officer = staff.byUsername("customer.service");
        Optional<Staff> compliance = staff.byUsername("compliance");
        if (officer.isEmpty() || compliance.isEmpty()) {
            return 0;
        }
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM customers WHERE created_by = :id",
                Map.of("id", officer.get().id()), Integer.class);
        if (existing == null || existing > 0) {
            return 0;
        }
        StaffPrincipal maker = officer.get().principal();
        StaffPrincipal checker = compliance.get().principal();
        List<Object[]> demo = List.of(
                new Object[] {person("Aline", "Uwase", "1990-05-01", "F", "RW", "NATIONAL_ID", "1199070012345012", null,
                        "Teacher", "0788 123 456", "Kigali City", "Gasabo", "Kimironko", "Salary", "800000", false, null), true},
                new Object[] {person("Jean Claude", "Niyonzima", "1985-02-14", "M", "RW", "NATIONAL_ID", "1198580023456023", null,
                        "Hardware trader", "0722 555 101", "Kigali City", "Kicukiro", "Niboye", "Business income", "65000000", false, null), true},
                new Object[] {person("Samuel", "Okello", "1988-09-30", "M", "UG", "PASSPORT", "B1234567", "2031-06-30",
                        "Engineer", "+256 772 123 456", "Western", "Rubavu", "Gisenyi", "Salary", "2500000", false, null), true},
                new Object[] {person("Diane", "Mukeshimana", "1978-11-08", "F", "RW", "NATIONAL_ID", "1197870034567034", null,
                        "District mayor", "0733 444 202", "Southern", "Huye", "Ngoma", "Salary and allowances", "3000000", true,
                        "Mayor of a district since 2021 (made up)"), false},
                new Object[] {company("Inzira Logistics Ltd", "Inzira", "100234567", "108345672", "2019-03-14", "Transport and logistics",
                        "0788 900 300", "Kigali City", "Gasabo", "Remera", "Trading income", "120000000",
                        List.of(owner("Jean Bosco Habimana", "RW", "NATIONAL_ID", "1198280045678045", "1982-07-02", "60"),
                                owner("Mary Achieng", "KE", "PASSPORT", "AK4471923", "1987-11-20", "40"))), true},
                new Object[] {company("Akagera Agro Ltd", null, "100987654", "109876543", "2022-08-01", "Agriculture",
                        "0789 111 222", "Eastern", "Kayonza", "Mukarange", "Sale of produce", "15000000",
                        List.of(owner("Eric Ndayisaba", "RW", "NATIONAL_ID", "1199180056789056", "1991-04-17", "100"))), false});
        int n = 0;
        for (Object[] d : demo) {
            CustomerService.Opened o = customers.open((CustomerIn) d[0], maker);
            if ((Boolean) d[1]) {
                approvals.approve(o.approvalId(), checker);
            }
            n++;
        }
        return n;
    }

    private static CustomerIn person(String first, String last, String born, String sex, String nationality, String idType,
                                     String idNumber, String idExpiry, String occupation, String phone, String province,
                                     String district, String sector, String funds, String turnover, boolean pep, String pepDetails) {
        return new CustomerIn("INDIVIDUAL", null, first, last, null, LocalDate.parse(born), sex, nationality, idType, idNumber,
                idExpiry == null ? null : LocalDate.parse(idExpiry), occupation, null, null, null, null, null, null, null,
                phone, first.toLowerCase().replace(" ", ".") + "." + last.toLowerCase() + "@example.rw", "RW", province, district,
                sector, null, null, null, funds, new BigDecimal(turnover), pep, pepDetails, List.of());
    }

    private static CustomerIn company(String legal, String trading, String rdb, String tin, String incorporated, String industry,
                                      String phone, String province, String district, String sector, String funds, String turnover,
                                      List<OwnerIn> owners) {
        return new CustomerIn("COMPANY", null, null, null, null, null, null, null, null, null, null, null, null, legal, trading,
                rdb, tin, LocalDate.parse(incorporated), industry, phone, null, "RW", province, district, sector, null, null, null,
                funds, new BigDecimal(turnover), false, null, owners);
    }

    private static OwnerIn owner(String name, String nationality, String idType, String idNumber, String born, String percent) {
        return new OwnerIn(name, nationality, idType, idNumber, LocalDate.parse(born), new BigDecimal(percent), false);
    }

    private LedgerService.Line line(String code, String debit, String credit) {
        UUID id = accounts.byCode(code).orElseThrow().id();
        return new LedgerService.Line(id, debit == null ? null : new BigDecimal(debit), credit == null ? null : new BigDecimal(credit), null);
    }

    private static String password(String prompt) {
        Console console = System.console();
        if (console != null) {
            char[] first = console.readPassword(prompt);
            char[] again = console.readPassword("Again: ");
            if (first == null || again == null || !new String(first).equals(new String(again))) {
                throw ApiException.invalid("passwords_differ", "password");
            }
            return new String(first);
        }
        try {
            String line = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            return Optional.ofNullable(line).orElse("");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> out = new HashMap<>();
        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                out.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return out;
    }
}
