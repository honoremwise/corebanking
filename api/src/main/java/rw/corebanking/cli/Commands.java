package rw.corebanking.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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
import rw.corebanking.common.ApiException;
import rw.corebanking.gl.GlAccounts;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.Role;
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

    public Commands(StaffService staffService, StaffRepository staff, NamedParameterJdbcTemplate jdbc, LedgerService ledger,
                    GlAccounts accounts) {
        this.staffService = staffService;
        this.staff = staff;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.accounts = accounts;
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
                case "seed-demo" -> seedDemo();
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
        System.out.println("Demo bank ready.");
        return 0;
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
