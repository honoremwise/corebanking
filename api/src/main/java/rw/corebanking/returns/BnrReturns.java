package rw.corebanking.returns;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The figures behind the returns to the National Bank of Rwanda, from the ledger (as at a date) and the sub-ledgers
 * (loans and exposures as they stand now): prudential ratios, loan classification and provisions by class and sector,
 * large exposures, deposits by product, size and depositor, and the open position in each foreign currency. The bank
 * files them in BNR's own templates; the screens print and export them.
 */
@Service
public class BnrReturns {

    static final BigDecimal HUNDRED = new BigDecimal("100");

    private final NamedParameterJdbcTemplate jdbc;
    private final rw.corebanking.calendar.BusinessDateService days;

    public BnrReturns(NamedParameterJdbcTemplate jdbc, rw.corebanking.calendar.BusinessDateService days) {
        this.jdbc = jdbc;
        this.days = days;
    }

    /**
     * Where loans and overdrafts are read from for a date: today (or later), the live records; an earlier day, the
     * snapshot close of business took at the end of the latest business day on or before it.
     */
    private record Book(String loans, String overdrafts, Map<String, Object> params, LocalDate snapshot) {}

    private Book book(LocalDate d) {
        Map<String, Object> params = new java.util.HashMap<>();
        params.put("d", d);
        if (!d.isBefore(days.current().date())) {
            return new Book("(SELECT id AS loan_id, customer_id, status, outstanding, days_past_due, class, provision, sector, restructured FROM loans WHERE status = 'ACTIVE')",
                    "(SELECT id AS account_id, customer_id, overdraft_limit, balance FROM accounts WHERE overdraft_limit > 0 OR balance < 0)", params, null);
        }
        LocalDate snap = jdbc.queryForObject("SELECT max(business_date) FROM loan_snapshots WHERE business_date <= :d", Map.of("d", d), LocalDate.class);
        LocalDate osnap = jdbc.queryForObject("SELECT max(business_date) FROM overdraft_snapshots WHERE business_date <= :d", Map.of("d", d), LocalDate.class);
        params.put("snap", snap == null ? LocalDate.of(1900, 1, 1) : snap);
        params.put("osnap", osnap == null ? LocalDate.of(1900, 1, 1) : osnap);
        return new Book("(SELECT loan_id, customer_id, status, outstanding, days_past_due, class, provision, sector, restructured FROM loan_snapshots WHERE business_date = :snap)",
                "(SELECT account_id, customer_id, overdraft_limit, balance FROM overdraft_snapshots WHERE business_date = :osnap)", params, snap);
    }

    private static String exposures(Book b) {
        return """
                SELECT c.id, c.number, c.display_name AS customer, c.risk_rating,
                       coalesce((SELECT sum(outstanding) FROM %1$s l WHERE l.customer_id = c.id), 0) AS loans,
                       coalesce((SELECT sum(greatest(overdraft_limit, -balance)) FROM %2$s o WHERE o.customer_id = c.id), 0) AS overdrafts,
                       coalesce((SELECT sum(outstanding) FROM %1$s l WHERE l.customer_id = c.id), 0)
                       + coalesce((SELECT sum(greatest(overdraft_limit, -balance)) FROM %2$s o WHERE o.customer_id = c.id), 0) AS exposure
                FROM customers c
                WHERE EXISTS (SELECT 1 FROM %1$s l WHERE l.customer_id = c.id) OR EXISTS (SELECT 1 FROM %2$s o WHERE o.customer_id = c.id)
                """.formatted(b.loans(), b.overdrafts());
    }

    /** Every postable GL's balance as at {@code d}: natural sign (assets and expenses debit, the rest credit), in RWF. */
    List<Map<String, Object>> balances(LocalDate d) {
        return jdbc.queryForList("""
                SELECT b.code, b.name, b.type, b.currency, b.own_balance,
                       CASE WHEN b.currency = 'RWF' THEN b.own_balance
                            ELSE round(b.own_balance * coalesce((SELECT r.mid FROM exchange_rates r WHERE r.currency = b.currency AND r.effective_on <= :d
                                                                 ORDER BY r.effective_on DESC, r.id DESC LIMIT 1), 0), 2) END AS balance,
                       coalesce((SELECT w.percent FROM risk_weights w WHERE w.gl_code = b.code), 100) AS weight
                FROM (SELECT a.code, a.name, a.type, a.currency,
                             coalesce(sum(CASE WHEN a.type IN ('ASSET', 'EXPENSE') THEN l.debit - l.credit ELSE l.credit - l.debit END), 0) AS own_balance
                      FROM gl_accounts a LEFT JOIN journal_lines l ON l.gl_account_id = a.id
                           AND l.entry_id IN (SELECT id FROM journal_entries WHERE business_date <= :d)
                      WHERE a.postable GROUP BY a.id) b
                ORDER BY b.code
                """, Map.of("d", d));
    }

    private static BigDecimal sum(List<Map<String, Object>> rows, java.util.function.Predicate<Map<String, Object>> which) {
        return rows.stream().filter(which).map(r -> (BigDecimal) r.get("balance")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static boolean code(Map<String, Object> r, String... prefixes) {
        String c = (String) r.get("code");
        for (String p : prefixes) {
            if (c.equals(p) || c.startsWith(p + "-")) {
                return true;
            }
        }
        return false;
    }

    /** The GL codes used for one lending role: the bank's own and any a loan product names instead. */
    private List<String> lending(String column, String bankCode) {
        List<String> codes = new ArrayList<>(jdbc.queryForList("""
                SELECT DISTINCT g.code FROM loan_products p JOIN gl_accounts g ON g.id = p.%s
                """.formatted(column), Map.of(), String.class));
        if (!codes.contains(bankCode)) {
            codes.add(bankCode);
        }
        return codes;
    }

    private static BigDecimal pct(BigDecimal a, BigDecimal b) {
        return b.signum() == 0 ? null : a.multiply(HUNDRED).divide(b, 2, RoundingMode.HALF_UP);
    }

    /** Core capital (equity plus this year's result so far): the base of most ratios. */
    public BigDecimal coreCapital(LocalDate d) {
        List<Map<String, Object>> b = balances(d);
        return sum(b, r -> "EQUITY".equals(r.get("type"))).add(sum(b, r -> "INCOME".equals(r.get("type")))).subtract(sum(b, r -> "EXPENSE".equals(r.get("type"))));
    }

    public Map<String, Object> prudential(LocalDate d) {
        List<Map<String, Object>> b = balances(d);
        BigDecimal capital = sum(b, r -> "EQUITY".equals(r.get("type"))).add(sum(b, r -> "INCOME".equals(r.get("type"))))
                .subtract(sum(b, r -> "EXPENSE".equals(r.get("type"))));
        BigDecimal assets = sum(b, r -> "ASSET".equals(r.get("type")));
        BigDecimal liquid = sum(b, r -> code(r, "1010", "1020", "1100", "1200", "1210", "1300"));
        BigDecimal deposits = sum(b, r -> code(r, "2010", "2020", "2030"));
        List<String> loanGls = lending("loans_gl_id", "1400");
        List<String> provisionGls = lending("provision_gl_id", "1490");
        BigDecimal loans = sum(b, r -> code(r, loanGls.toArray(String[]::new)));
        BigDecimal provisions = sum(b, r -> code(r, provisionGls.toArray(String[]::new))).negate();
        BigDecimal rwa = b.stream().filter(r -> "ASSET".equals(r.get("type")))
                .map(r -> ((BigDecimal) r.get("balance")).multiply((BigDecimal) r.get("weight")).divide(HUNDRED, 2, RoundingMode.HALF_UP))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Book src = book(d);
        Map<String, Object> book = jdbc.queryForMap("""
                SELECT coalesce(sum(outstanding), 0) AS outstanding,
                       coalesce(sum(outstanding) FILTER (WHERE class IN (SELECT code FROM loan_classes WHERE non_performing)), 0) AS npl
                FROM %s l
                """.formatted(src.loans()), src.params());
        Map<String, Object> largest = jdbc.queryForList(exposures(src) + " ORDER BY exposure DESC LIMIT 1", src.params()).stream().findFirst().orElse(Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", d);
        out.put("core_capital", capital);
        out.put("total_assets", assets);
        out.put("risk_weighted_assets", rwa);
        out.put("capital_adequacy_ratio", pct(capital, rwa));
        out.put("liquid_assets", liquid);
        out.put("customer_deposits", deposits);
        out.put("liquid_assets_to_deposits", pct(liquid, deposits));
        out.put("gross_loans", loans);
        out.put("provisions", provisions);
        out.put("loans_to_deposits", pct(loans, deposits));
        out.put("npl_ratio", pct((BigDecimal) book.get("npl"), (BigDecimal) book.get("outstanding")));
        out.put("provision_coverage", pct(provisions, (BigDecimal) book.get("npl")));
        out.put("largest_exposure", largest.isEmpty() ? null : largest.get("exposure"));
        out.put("largest_exposure_to_capital", largest.isEmpty() ? null : pct((BigDecimal) largest.get("exposure"), capital));
        out.put("single_obligor_limit", jdbc.queryForObject("SELECT single_obligor_limit FROM bank_limits", Map.of(), BigDecimal.class));
        return out;
    }

    public Map<String, Object> loanClassification(LocalDate d) {
        Book src = book(d);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", d);
        out.put("by_class", jdbc.queryForList("""
                SELECT k.code, k.name, k.min_days_past_due, k.provision_percent, k.non_performing, count(l.loan_id) AS loans,
                       coalesce(sum(l.outstanding), 0) AS outstanding, coalesce(sum(l.provision), 0) AS provision
                FROM loan_classes k LEFT JOIN %s l ON l.class = k.code
                GROUP BY k.code, k.name, k.min_days_past_due, k.provision_percent, k.non_performing ORDER BY k.min_days_past_due
                """.formatted(src.loans()), src.params()));
        out.put("by_sector", jdbc.queryForList("""
                SELECT sector, count(*) AS loans, sum(outstanding) AS outstanding,
                       coalesce(sum(outstanding) FILTER (WHERE class IN (SELECT code FROM loan_classes WHERE non_performing)), 0) AS non_performing,
                       sum(provision) AS provision
                FROM %s l GROUP BY sector ORDER BY sum(outstanding) DESC
                """.formatted(src.loans()), src.params()));
        out.put("interest_in_suspense", jdbc.queryForObject("""
                SELECT coalesce(sum(l.credit - l.debit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id
                JOIN journal_entries j ON j.id = l.entry_id WHERE g.code IN (:codes) AND j.business_date <= :d
                """, Map.of("d", d, "codes", lending("suspense_gl_id", "2460")), BigDecimal.class));
        out.put("restructured", jdbc.queryForMap("""
                SELECT count(*) AS loans, coalesce(sum(outstanding), 0) AS outstanding,
                       coalesce(sum(outstanding) FILTER (WHERE class IN (SELECT code FROM loan_classes WHERE non_performing)), 0) AS non_performing
                FROM %s l WHERE restructured
                """.formatted(src.loans()), src.params()));
        out.put("written_off", jdbc.queryForMap("""
                SELECT count(*) AS loans, coalesce(sum(e.amount), 0) AS amount FROM loan_events e JOIN journal_entries j ON j.id = e.journal_id
                WHERE e.kind = 'WRITE_OFF' AND j.business_date <= :d
                """, Map.of("d", d)));
        out.put("note", src.snapshot() == null ? "Loans as they stand now." : "Loans as at close of business on " + src.snapshot() + ".");
        return out;
    }

    /** Each borrower's exposure against core capital: those at 10% or more are large exposures; the top 20 are listed. */
    public Map<String, Object> largeExposures(LocalDate d) {
        BigDecimal capital = coreCapital(d);
        List<Map<String, Object>> rows = new ArrayList<>();
        Book src = book(d);
        for (Map<String, Object> r : jdbc.queryForList(exposures(src) + " ORDER BY exposure DESC LIMIT 20", src.params())) {
            Map<String, Object> x = new LinkedHashMap<>(r);
            BigDecimal share = pct((BigDecimal) r.get("exposure"), capital);
            x.put("percent_of_capital", share);
            x.put("large", share != null && share.compareTo(BigDecimal.TEN) >= 0);
            rows.add(x);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", d);
        out.put("core_capital", capital);
        out.put("rows", rows);
        return out;
    }

    /** Deposits by product, size and depositor, each account's balance as at the end of {@code d} (from its entries). */
    public Map<String, Object> deposits(LocalDate d) {
        Map<String, Object> out = new LinkedHashMap<>();
        String held = """
                (SELECT a.id, a.product_id, a.customer_id, a.currency, b.balance,
                        CASE WHEN a.currency = 'RWF' THEN b.balance ELSE round(b.balance * coalesce((SELECT r.mid FROM exchange_rates r
                          WHERE r.currency = a.currency AND r.effective_on <= :d ORDER BY r.effective_on DESC, r.id DESC LIMIT 1), 0), 2) END AS rwf
                 FROM accounts a CROSS JOIN LATERAL (SELECT coalesce((SELECT e.balance_after FROM account_entries e WHERE e.account_id = a.id
                          AND e.business_date <= :d ORDER BY e.id DESC LIMIT 1), 0) AS balance) b
                 WHERE b.balance > 0) h
                """;
        out.put("as_of", d);
        out.put("by_product", jdbc.queryForList("""
                SELECT p.code, p.name, p.line, h.currency, count(*) AS accounts, sum(h.balance) AS balance, sum(h.rwf) AS balance_rwf
                FROM %s JOIN products p ON p.id = h.product_id GROUP BY p.code, p.name, p.line, h.currency ORDER BY p.line, p.code
                """.formatted(held), Map.of("d", d)));
        out.put("by_size", jdbc.queryForList("""
                SELECT band, count(*) AS accounts, sum(rwf) AS balance_rwf FROM (
                    SELECT h.rwf, CASE WHEN h.rwf < 1000000 THEN '1. below 1M' WHEN h.rwf < 10000000 THEN '2. 1M to 10M'
                                       WHEN h.rwf < 100000000 THEN '3. 10M to 100M' ELSE '4. 100M and above' END AS band FROM %s) x
                GROUP BY band ORDER BY band
                """.formatted(held), Map.of("d", d)));
        List<Map<String, Object>> top = jdbc.queryForList("""
                SELECT c.number, c.display_name AS customer, sum(h.rwf) AS balance_rwf FROM %s JOIN customers c ON c.id = h.customer_id
                GROUP BY c.number, c.display_name ORDER BY sum(h.rwf) DESC LIMIT 20
                """.formatted(held), Map.of("d", d));
        BigDecimal total = jdbc.queryForObject("SELECT coalesce(sum(h.rwf), 0) FROM %s".formatted(held), Map.of("d", d), BigDecimal.class);
        List<Map<String, Object>> topRows = new ArrayList<>();
        for (Map<String, Object> r : top) {
            Map<String, Object> x = new LinkedHashMap<>(r);
            x.put("percent_of_deposits", pct((BigDecimal) r.get("balance_rwf"), total));
            topRows.add(x);
        }
        out.put("top_depositors", topRows);
        out.put("total_rwf", total);
        out.put("note", "Balances at the end of " + d + "; foreign currency at that day's mid rate.");
        return out;
    }

    /** Net open position per currency: what the bank holds (long) or owes (short) in it, against core capital. */
    public Map<String, Object> fxPosition(LocalDate d) {
        BigDecimal capital = coreCapital(d);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList("""
                SELECT c.code,
                       coalesce((SELECT sum(l.credit - l.debit) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id JOIN journal_entries j ON j.id = l.entry_id
                                 WHERE g.code = '1950-' || c.code AND j.business_date <= :d), 0) AS position,
                       (SELECT r.mid FROM exchange_rates r WHERE r.currency = c.code AND r.effective_on <= :d ORDER BY r.effective_on DESC, r.id DESC LIMIT 1) AS mid
                FROM currencies c WHERE c.code <> 'RWF' ORDER BY c.code
                """, Map.of("d", d))) {
            BigDecimal position = (BigDecimal) c.get("position");
            BigDecimal mid = c.get("mid") == null ? BigDecimal.ZERO : (BigDecimal) c.get("mid");
            BigDecimal rwfValue = position.multiply(mid).setScale(2, RoundingMode.HALF_UP);
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("currency", ((String) c.get("code")).trim());
            x.put("position", position);
            x.put("side", position.signum() > 0 ? "LONG" : position.signum() < 0 ? "SHORT" : "FLAT");
            x.put("mid", c.get("mid"));
            x.put("rwf", rwfValue);
            x.put("percent_of_capital", pct(rwfValue.abs(), capital));
            rows.add(x);
        }
        BigDecimal longs = rows.stream().map(r -> (BigDecimal) r.get("rwf")).filter(v -> v.signum() > 0).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal shorts = rows.stream().map(r -> (BigDecimal) r.get("rwf")).filter(v -> v.signum() < 0).reduce(BigDecimal.ZERO, BigDecimal::add).abs();
        BigDecimal overall = longs.max(shorts);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", d);
        out.put("core_capital", capital);
        out.put("rows", rows);
        out.put("overall_open_position", overall);
        out.put("overall_percent_of_capital", pct(overall, capital));
        return out;
    }
}
