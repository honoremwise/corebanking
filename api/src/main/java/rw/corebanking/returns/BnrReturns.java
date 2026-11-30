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

    public BnrReturns(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
        BigDecimal loans = sum(b, r -> code(r, "1400"));
        BigDecimal provisions = sum(b, r -> code(r, "1490")).negate();
        BigDecimal rwa = b.stream().filter(r -> "ASSET".equals(r.get("type")))
                .map(r -> ((BigDecimal) r.get("balance")).multiply((BigDecimal) r.get("weight")).divide(HUNDRED, 2, RoundingMode.HALF_UP))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> book = jdbc.queryForMap("""
                SELECT coalesce(sum(outstanding), 0) AS outstanding,
                       coalesce(sum(outstanding) FILTER (WHERE class IN ('SUBSTANDARD', 'DOUBTFUL', 'LOSS')), 0) AS npl
                FROM loans WHERE status = 'ACTIVE'
                """, Map.of());
        Map<String, Object> largest = jdbc.queryForList(EXPOSURES + " ORDER BY exposure DESC LIMIT 1", Map.of()).stream().findFirst().orElse(Map.of());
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

    public Map<String, Object> loanClassification() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("by_class", jdbc.queryForList("""
                SELECT k.code, k.name, k.min_days_past_due, k.provision_percent, count(l.id) AS loans, coalesce(sum(l.outstanding), 0) AS outstanding,
                       coalesce(sum(l.provision), 0) AS provision
                FROM loan_classes k LEFT JOIN loans l ON l.class = k.code AND l.status = 'ACTIVE'
                GROUP BY k.code, k.name, k.min_days_past_due, k.provision_percent ORDER BY k.min_days_past_due
                """, Map.of()));
        out.put("by_sector", jdbc.queryForList("""
                SELECT sector, count(*) AS loans, sum(outstanding) AS outstanding,
                       sum(outstanding) FILTER (WHERE class IN ('SUBSTANDARD', 'DOUBTFUL', 'LOSS')) AS non_performing, sum(provision) AS provision
                FROM loans WHERE status = 'ACTIVE' GROUP BY sector ORDER BY sum(outstanding) DESC
                """, Map.of()));
        out.put("written_off", jdbc.queryForMap("""
                SELECT count(*) AS loans, coalesce(sum(e.amount), 0) AS amount FROM loan_events e WHERE e.kind = 'WRITE_OFF'
                """, Map.of()));
        return out;
    }

    static final String EXPOSURES = """
            SELECT c.id, c.number, c.display_name AS customer, c.risk_rating,
                   coalesce((SELECT sum(outstanding) FROM loans WHERE customer_id = c.id AND status = 'ACTIVE'), 0) AS loans,
                   coalesce((SELECT sum(greatest(overdraft_limit, -balance)) FROM accounts WHERE customer_id = c.id AND (overdraft_limit > 0 OR balance < 0)), 0) AS overdrafts,
                   coalesce((SELECT sum(outstanding) FROM loans WHERE customer_id = c.id AND status = 'ACTIVE'), 0)
                   + coalesce((SELECT sum(greatest(overdraft_limit, -balance)) FROM accounts WHERE customer_id = c.id AND (overdraft_limit > 0 OR balance < 0)), 0) AS exposure
            FROM customers c
            WHERE EXISTS (SELECT 1 FROM loans WHERE customer_id = c.id AND status = 'ACTIVE')
               OR EXISTS (SELECT 1 FROM accounts WHERE customer_id = c.id AND (overdraft_limit > 0 OR balance < 0))
            """;

    /** Each borrower's exposure against core capital: those at 10% or more are large exposures; the top 20 are listed. */
    public Map<String, Object> largeExposures(LocalDate d) {
        BigDecimal capital = coreCapital(d);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(EXPOSURES + " ORDER BY exposure DESC LIMIT 20", Map.of())) {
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

    public Map<String, Object> deposits(LocalDate d) {
        Map<String, Object> out = new LinkedHashMap<>();
        String rwf = """
                (CASE WHEN a.currency = 'RWF' THEN a.balance ELSE round(a.balance * coalesce((SELECT r.mid FROM exchange_rates r WHERE r.currency = a.currency
                  AND r.effective_on <= :d ORDER BY r.effective_on DESC, r.id DESC LIMIT 1), 0), 2) END)
                """;
        out.put("by_product", jdbc.queryForList("""
                SELECT p.code, p.name, p.line, a.currency, count(*) AS accounts, sum(a.balance) AS balance, sum(%s) AS balance_rwf
                FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.status IN ('ACTIVE', 'DORMANT') AND a.balance > 0
                GROUP BY p.code, p.name, p.line, a.currency ORDER BY p.line, p.code
                """.formatted(rwf), Map.of("d", d)));
        out.put("by_size", jdbc.queryForList("""
                SELECT band, count(*) AS accounts, sum(rwf) AS balance_rwf FROM (
                    SELECT %s AS rwf, CASE WHEN %s < 1000000 THEN '1. below 1M' WHEN %s < 10000000 THEN '2. 1M to 10M'
                                          WHEN %s < 100000000 THEN '3. 10M to 100M' ELSE '4. 100M and above' END AS band
                    FROM accounts a WHERE a.status IN ('ACTIVE', 'DORMANT') AND a.balance > 0) x
                GROUP BY band ORDER BY band
                """.formatted(rwf, rwf, rwf, rwf), Map.of("d", d)));
        List<Map<String, Object>> top = jdbc.queryForList("""
                SELECT c.number, c.display_name AS customer, sum(%s) AS balance_rwf FROM accounts a JOIN customers c ON c.id = a.customer_id
                WHERE a.status IN ('ACTIVE', 'DORMANT') AND a.balance > 0 GROUP BY c.number, c.display_name ORDER BY sum(%s) DESC LIMIT 20
                """.formatted(rwf, rwf), Map.of("d", d));
        BigDecimal total = jdbc.queryForObject("SELECT coalesce(sum(%s), 0) FROM accounts a WHERE a.status IN ('ACTIVE', 'DORMANT') AND a.balance > 0"
                .formatted(rwf), Map.of("d", d), BigDecimal.class);
        List<Map<String, Object>> topRows = new ArrayList<>();
        for (Map<String, Object> r : top) {
            Map<String, Object> x = new LinkedHashMap<>(r);
            x.put("percent_of_deposits", pct((BigDecimal) r.get("balance_rwf"), total));
            topRows.add(x);
        }
        out.put("top_depositors", topRows);
        out.put("total_rwf", total);
        out.put("note", "Balances as they stand now; foreign currency at the mid rate of " + d + ".");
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
