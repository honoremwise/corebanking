package rw.corebanking.reports;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.calendar.BusinessDateService;

@RestController
@RequestMapping("/api/reports")
public class ReportController {

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDateService days;

    public ReportController(NamedParameterJdbcTemplate jdbc, BusinessDateService days) {
        this.jdbc = jdbc;
        this.days = days;
    }

    public record TrialLine(String code, String name, String type, String currency, BigDecimal debit, BigDecimal credit,
                            BigDecimal balance) {}

    /**
     * Every postable account's debits and credits up to a business date (the open day by default). Balances are
     * shown on the side the account normally sits on: debit for assets and expenses, credit for the others.
     */
    @GetMapping("/trial-balance")
    @PreAuthorize("hasAuthority('report.financial')")
    public Map<String, Object> trialBalance(@RequestParam(required = false) LocalDate date) {
        LocalDate asOf = date == null ? days.current().date() : date;
        List<TrialLine> lines = jdbc.query("""
                SELECT a.code, a.name, a.type, a.currency, COALESCE(sum(l.debit), 0) AS debit, COALESCE(sum(l.credit), 0) AS credit
                FROM gl_accounts a
                LEFT JOIN journal_lines l ON l.gl_account_id = a.id
                     AND l.entry_id IN (SELECT id FROM journal_entries WHERE business_date <= :d)
                WHERE a.postable GROUP BY a.id ORDER BY a.code
                """, Map.of("d", asOf), (rs, i) -> {
            BigDecimal debit = rs.getBigDecimal("debit");
            BigDecimal credit = rs.getBigDecimal("credit");
            String type = rs.getString("type");
            boolean debitSide = "ASSET".equals(type) || "EXPENSE".equals(type);
            return new TrialLine(rs.getString("code"), rs.getString("name"), type, rs.getString("currency"), debit, credit,
                    debitSide ? debit.subtract(credit) : credit.subtract(debit));
        });
        Map<String, BigDecimal[]> totals = new LinkedHashMap<>();
        for (TrialLine l : lines) {
            BigDecimal[] t = totals.computeIfAbsent(l.currency(), c -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            t[0] = t[0].add(l.debit());
            t[1] = t[1].add(l.credit());
        }
        List<Map<String, Object>> byCurrency = totals.entrySet().stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("currency", e.getKey());
            m.put("debit", e.getValue()[0]);
            m.put("credit", e.getValue()[1]);
            m.put("balanced", e.getValue()[0].compareTo(e.getValue()[1]) == 0);
            return m;
        }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", asOf);
        out.put("lines", lines);
        out.put("totals", byCurrency);
        return out;
    }

    /**
     * Balance sheet at a business date: assets against liabilities and equity, with the profit not yet closed to
     * retained earnings shown in equity (so the two sides agree).
     */
    @GetMapping("/balance-sheet")
    @PreAuthorize("hasAuthority('report.financial')")
    public Map<String, Object> balanceSheet(@RequestParam(required = false) LocalDate date) {
        LocalDate asOf = date == null ? days.current().date() : date;
        // Foreign-currency accounts are shown in RWF at the mid rate in force on the day (and in their own currency).
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT b.code, b.name, b.type, b.currency, b.own_balance,
                       CASE WHEN b.currency = 'RWF' THEN b.own_balance
                            ELSE round(b.own_balance * coalesce((SELECT r.mid FROM exchange_rates r WHERE r.currency = b.currency AND r.effective_on <= :d
                                                                 ORDER BY r.effective_on DESC, r.id DESC LIMIT 1), 0), 2) END AS balance
                FROM (SELECT a.code, a.name, a.type, a.currency,
                             coalesce(sum(CASE WHEN a.type IN ('ASSET', 'EXPENSE') THEN l.debit - l.credit ELSE l.credit - l.debit END), 0) AS own_balance
                      FROM gl_accounts a LEFT JOIN journal_lines l ON l.gl_account_id = a.id
                           AND l.entry_id IN (SELECT id FROM journal_entries WHERE business_date <= :d)
                      WHERE a.postable GROUP BY a.id) b
                ORDER BY b.code
                """, Map.of("d", asOf));
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            totals.merge((String) r.get("type"), (BigDecimal) r.get("balance"), BigDecimal::add);
        }
        BigDecimal profit = totals.getOrDefault("INCOME", BigDecimal.ZERO).subtract(totals.getOrDefault("EXPENSE", BigDecimal.ZERO));
        BigDecimal assets = totals.getOrDefault("ASSET", BigDecimal.ZERO);
        BigDecimal liabilities = totals.getOrDefault("LIABILITY", BigDecimal.ZERO);
        BigDecimal equity = totals.getOrDefault("EQUITY", BigDecimal.ZERO).add(profit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", asOf);
        out.put("assets", rows.stream().filter(r -> "ASSET".equals(r.get("type"))).toList());
        out.put("liabilities", rows.stream().filter(r -> "LIABILITY".equals(r.get("type"))).toList());
        out.put("equity", rows.stream().filter(r -> "EQUITY".equals(r.get("type"))).toList());
        out.put("profit_for_the_period", profit);
        out.put("total_assets", assets);
        out.put("total_liabilities", liabilities);
        out.put("total_equity", equity);
        out.put("balanced", assets.compareTo(liabilities.add(equity)) == 0);
        return out;
    }

    /** Income and expenses booked between two business dates. */
    @GetMapping("/income-statement")
    @PreAuthorize("hasAuthority('report.financial')")
    public Map<String, Object> incomeStatement(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate t = to == null ? days.current().date() : to;
        LocalDate f = from == null ? t.withDayOfYear(1) : from;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.code, a.name, a.type, coalesce(sum(CASE WHEN a.type = 'EXPENSE' THEN l.debit - l.credit ELSE l.credit - l.debit END), 0) AS amount
                FROM gl_accounts a LEFT JOIN journal_lines l ON l.gl_account_id = a.id
                     AND l.entry_id IN (SELECT id FROM journal_entries WHERE business_date BETWEEN :f AND :t)
                WHERE a.postable AND a.type IN ('INCOME', 'EXPENSE') GROUP BY a.id ORDER BY a.code
                """, Map.of("f", f, "t", t));
        BigDecimal income = rows.stream().filter(r -> "INCOME".equals(r.get("type"))).map(r -> (BigDecimal) r.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal expenses = rows.stream().filter(r -> "EXPENSE".equals(r.get("type"))).map(r -> (BigDecimal) r.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", f);
        out.put("to", t);
        out.put("income", rows.stream().filter(r -> "INCOME".equals(r.get("type"))).toList());
        out.put("expenses", rows.stream().filter(r -> "EXPENSE".equals(r.get("type"))).toList());
        out.put("total_income", income);
        out.put("total_expenses", expenses);
        out.put("profit", income.subtract(expenses));
        return out;
    }

    /**
     * The proof that sub-ledgers and the GL agree: each GL account behind a product against the sum of its accounts'
     * balances, and the cash GLs (1010 vaults, 1020 tills) against the vaults and tills.
     */
    @GetMapping("/reconciliation")
    @PreAuthorize("hasAuthority('report.financial')")
    public List<Map<String, Object>> reconciliation() {
        List<Map<String, Object>> rows = new java.util.ArrayList<>(jdbc.queryForList("""
                SELECT g.code, g.name, 'Customer accounts' AS what,
                       coalesce((SELECT sum(l.credit - l.debit) FROM journal_lines l WHERE l.gl_account_id = g.id), 0) AS gl,
                       coalesce((SELECT sum(a.balance) FROM accounts a JOIN products p ON p.id = a.product_id WHERE p.balance_gl_id = g.id), 0) AS sub_ledger
                FROM gl_accounts g WHERE g.id IN (SELECT balance_gl_id FROM products) ORDER BY g.code
                """, Map.of()));
        rows.addAll(jdbc.queryForList("""
                SELECT g.code, g.name, CASE g.code WHEN '1010' THEN 'Branch vaults' ELSE 'Tellers'' tills' END AS what,
                       coalesce((SELECT sum(l.debit - l.credit) FROM journal_lines l WHERE l.gl_account_id = g.id), 0) AS gl,
                       CASE g.code WHEN '1010' THEN coalesce((SELECT sum(balance) FROM vaults), 0)
                                   ELSE coalesce((SELECT sum(balance) FROM tills WHERE status <> 'CLOSED'), 0) END AS sub_ledger
                FROM gl_accounts g WHERE g.code IN ('1010', '1020') ORDER BY g.code
                """, Map.of()));
        // Lending: each GL a loan product books to (its own, or the bank's) against the loans of the products using it.
        String[][] lending = {
                {"loans_gl_id", "1400", "Loans outstanding", "l.outstanding"},
                {"interest_receivable_gl_id", "1410", "Interest due on loans",
                        "CASE WHEN l.status = 'ACTIVE' THEN (SELECT coalesce(sum(s.interest - s.paid_interest), 0) FROM loan_schedule s WHERE s.loan_id = l.id AND s.interest_recognised) ELSE 0 END"},
                {"provision_gl_id", "1490", "Provisions on loans", "l.provision"},
                {"deferred_fee_gl_id", "2450", "Loan fees not yet earned", "l.deferred_fee"},
                {"suspense_gl_id", "2460", "Interest in suspense", "(SELECT coalesce(sum(s.suspended), 0) FROM loan_schedule s WHERE s.loan_id = l.id)"}};
        for (String[] role : lending) {
            Map<java.util.UUID, java.math.BigDecimal> sub = new java.util.LinkedHashMap<>();
            sub.put(jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = :c", Map.of("c", role[1]), java.util.UUID.class), java.math.BigDecimal.ZERO);
            jdbc.query("""
                    SELECT gl, coalesce(sum(v), 0) AS amount FROM (
                        SELECT coalesce(p.%1$s, (SELECT id FROM gl_accounts WHERE code = '%2$s')) AS gl, %3$s AS v
                        FROM loans l JOIN loan_products p ON p.id = l.product_id) x GROUP BY gl
                    """.formatted(role[0], role[1], role[3]), Map.of(), rs -> {
                        sub.merge(rs.getObject("gl", java.util.UUID.class), rs.getBigDecimal("amount"), java.math.BigDecimal::add);
                    });
            for (Map.Entry<java.util.UUID, java.math.BigDecimal> e : sub.entrySet()) {
                Map<String, Object> g = jdbc.queryForMap("""
                        SELECT g.code, g.name, coalesce((SELECT sum(CASE WHEN g.type = 'ASSET' AND g.code <> :prov THEN l.debit - l.credit ELSE l.credit - l.debit END)
                                 FROM journal_lines l WHERE l.gl_account_id = g.id), 0) AS gl
                        FROM gl_accounts g WHERE g.id = :id
                        """, Map.of("id", e.getKey(), "prov", role[0].equals("provision_gl_id")
                        ? jdbc.queryForObject("SELECT code FROM gl_accounts WHERE id = :id", Map.of("id", e.getKey()), String.class) : "-"));
                Map<String, Object> row = new java.util.LinkedHashMap<>(g);
                row.put("what", role[2]);
                row.put("sub_ledger", e.getValue());
                rows.add(row);
            }
        }
        rows.addAll(jdbc.queryForList("""
                SELECT g.code, g.name, CASE WHEN g.code LIKE '1010-%' THEN 'Vault cash (' ELSE 'Till cash (' END || g.currency || ')' AS what,
                       coalesce((SELECT sum(l.debit - l.credit) FROM journal_lines l WHERE l.gl_account_id = g.id), 0) AS gl,
                       coalesce((SELECT sum(f.balance) FROM foreign_cash f WHERE f.currency = g.currency
                                 AND f.holder = CASE WHEN g.code LIKE '1010-%' THEN 'VAULT' ELSE 'TILL' END), 0) AS sub_ledger
                FROM gl_accounts g WHERE g.code LIKE '1010-%' OR g.code LIKE '1020-%' ORDER BY g.code
                """, Map.of()));
        for (Map<String, Object> r : rows) {
            BigDecimal gl = (BigDecimal) r.get("gl");
            BigDecimal sub = (BigDecimal) r.get("sub_ledger");
            r.put("difference", gl.subtract(sub));
            r.put("agrees", gl.compareTo(sub) == 0);
        }
        return rows;
    }
}
