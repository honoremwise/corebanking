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
    @PreAuthorize("hasAnyRole('FINANCE', 'AUDITOR')")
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
}
