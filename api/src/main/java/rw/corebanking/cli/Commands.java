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

    public Commands(StaffService staffService, StaffRepository staff, NamedParameterJdbcTemplate jdbc, LedgerService ledger,
                    GlAccounts accounts, CustomerService customers, ApprovalService approvals) {
        this.staffService = staffService;
        this.staff = staff;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.accounts = accounts;
        this.customers = customers;
        this.approvals = approvals;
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
        Staff s = staffService.create(username, name, options.get("email"), null, EnumSet.of(Role.ADMIN), password, false, "command line");
        System.out.println("Administrator " + s.username() + " created. They register an authenticator app at their first sign-in.");
        return 0;
    }

    private static final List<String[]> BRANCHES = List.of(
            new String[] {"HQ", "Head Office, Kigali"}, new String[] {"REM", "Remera branch"}, new String[] {"MUS", "Musanze branch"});

    private static final List<Object[]> DEMO_STAFF = List.of(
            new Object[] {"finance.maker", "Aline Uwase (finance, demo)", EnumSet.of(Role.FINANCE)},
            new Object[] {"finance.checker", "Eric Nkurunziza (finance, demo)", EnumSet.of(Role.FINANCE)},
            new Object[] {"operations", "Diane Mukamana (operations, demo)", EnumSet.of(Role.OPERATIONS)},
            new Object[] {"auditor", "Jean Habimana (internal audit, demo)", EnumSet.of(Role.AUDITOR)},
            new Object[] {"customer.service", "Grace Ingabire (customer service, demo)", EnumSet.of(Role.CUSTOMER_SERVICE)},
            new Object[] {"compliance", "Patrick Mugisha (compliance, demo)", EnumSet.of(Role.COMPLIANCE)});

    /** Made-up branches, staff and opening balances, for a demonstration. Run again, it adds what is missing. */
    @SuppressWarnings("unchecked")
    private int seedDemo() {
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
                staffService.create((String) d[0], (String) d[1], d[0] + "@demo-bank.rw", branches.get("HQ"), (Set<Role>) d[2], password, false, "seed-demo");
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
