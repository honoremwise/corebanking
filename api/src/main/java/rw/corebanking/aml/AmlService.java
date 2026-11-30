package rw.corebanking.aml;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.customer.CustomerRisk;
import rw.corebanking.security.StaffPrincipal;

/**
 * Transaction monitoring and KYC review. At close of business the day's account entries (RWF accounts) are checked
 * against the rules; each hit is an alert (once per rule, account and day). Compliance reviews each alert: closed as
 * explained (with the reason), or reported to the FIU (with the STR reference). Rule thresholds change only with a
 * second compliance officer. Customers come up for KYC review by their risk (yearly for high risk, two years for
 * medium, three for low); compliance records each review, which sets the next date.
 */
@Service
public class AmlService {

    public static final String RULES_KIND = "AML_RULES";

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;

    public AmlService(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, BusinessDateService days, AuditService audit) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    // ---- rules ---------------------------------------------------------------------------------------------------

    public record RuleIn(String code, BigDecimal threshold, Boolean enabled) {}

    public List<Map<String, Object>> rules() {
        return jdbc.queryForList("SELECT * FROM aml_rules ORDER BY code", Map.of());
    }

    @Transactional
    public UUID requestRules(List<RuleIn> in, StaffPrincipal maker) {
        if (in == null || in.isEmpty()) {
            throw ApiException.invalid("required", "rules");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        StringBuilder summary = new StringBuilder("AML rules:");
        for (int i = 0; i < in.size(); i++) {
            RuleIn r = in.get(i);
            String code = r.code() == null ? "" : r.code().trim().toUpperCase(Locale.ROOT);
            Integer known = jdbc.queryForObject("SELECT count(*) FROM aml_rules WHERE code = :c", Map.of("c", code), Integer.class);
            if (known == null || known == 0) {
                throw ApiException.invalid("unknown_rule", "rules." + i + ".code");
            }
            BigDecimal t = Money.positive(r.threshold(), "rules." + i + ".threshold");
            boolean on = r.enabled() == null || r.enabled();
            rows.add(Map.of("code", code, "threshold", t.toPlainString(), "enabled", on));
            summary.append(' ').append(code).append(' ').append(on ? Money.text(t) : "off").append(';');
        }
        String text = summary.length() > 300 ? summary.substring(0, 300) : summary.toString();
        return approvals.create(RULES_KIND, text, Map.of("rules", rows), maker);
    }

    @Transactional
    public String approveRules(JsonNode p) {
        for (JsonNode r : p.get("rules")) {
            jdbc.update("UPDATE aml_rules SET threshold = :t, enabled = :e WHERE code = :c", new MapSqlParameterSource()
                    .addValue("t", new BigDecimal(r.get("threshold").asText())).addValue("e", r.get("enabled").asBoolean())
                    .addValue("c", r.get("code").asText()));
        }
        audit.record("aml.rules_changed", "aml_rules", "all", Map.of());
        return "rules";
    }

    // ---- screening -----------------------------------------------------------------------------------------------

    private BigDecimal threshold(String rule) {
        List<BigDecimal> t = jdbc.queryForList("SELECT threshold FROM aml_rules WHERE code = :c AND enabled", Map.of("c", rule), BigDecimal.class);
        return t.isEmpty() ? null : t.get(0);
    }

    /** Checks the day's entries against every enabled rule; returns how many alerts were raised. */
    public int screen(LocalDate day) {
        int raised = 0;
        BigDecimal large = threshold("LARGE_CASH");
        if (large != null) {
            for (Map<String, Object> e : jdbc.queryForList("""
                    SELECT e.account_id, a.customer_id, greatest(e.debit, e.credit) AS amount, e.code FROM account_entries e
                    JOIN accounts a ON a.id = e.account_id
                    WHERE e.business_date = :d AND e.code IN ('DEP', 'WDL') AND greatest(e.debit, e.credit) >= :t AND a.currency = 'RWF'
                    """, new MapSqlParameterSource().addValue("d", day).addValue("t", large))) {
                raised += raise("LARGE_CASH", e, day, ("DEP".equals(e.get("code")) ? "Cash deposit of " : "Cash withdrawal of ")
                        + Money.text((BigDecimal) e.get("amount")) + " RWF");
            }
        }
        BigDecimal structuring = threshold("STRUCTURING");
        if (structuring != null) {
            BigDecimal cap = large == null ? new BigDecimal("999999999999") : large;
            for (Map<String, Object> e : jdbc.queryForList("""
                    SELECT e.account_id, a.customer_id, sum(e.credit) AS amount, count(*) AS n FROM account_entries e JOIN accounts a ON a.id = e.account_id
                    WHERE e.business_date = :d AND e.code = 'DEP' AND e.credit < :cap AND a.currency = 'RWF'
                    GROUP BY e.account_id, a.customer_id HAVING count(*) >= 3 AND sum(e.credit) >= :t
                    """, new MapSqlParameterSource().addValue("d", day).addValue("t", structuring).addValue("cap", cap))) {
                raised += raise("STRUCTURING", e, day, e.get("n") + " cash deposits below the large-cash threshold, "
                        + Money.text((BigDecimal) e.get("amount")) + " RWF in all");
            }
        }
        BigDecimal high = threshold("HIGH_RISK");
        if (high != null) {
            for (Map<String, Object> e : jdbc.queryForList("""
                    SELECT e.account_id, a.customer_id, max(greatest(e.debit, e.credit)) AS amount, c.risk_rating, c.pep
                    FROM account_entries e JOIN accounts a ON a.id = e.account_id JOIN customers c ON c.id = a.customer_id
                    WHERE e.business_date = :d AND (c.risk_rating = 'HIGH' OR c.pep) AND greatest(e.debit, e.credit) >= :t AND a.currency = 'RWF'
                      AND e.code NOT IN ('INT', 'CHG', 'ODI')
                    GROUP BY e.account_id, a.customer_id, c.risk_rating, c.pep
                    """, new MapSqlParameterSource().addValue("d", day).addValue("t", high))) {
                raised += raise("HIGH_RISK", e, day, "Movement of " + Money.text((BigDecimal) e.get("amount")) + " RWF on a "
                        + (Boolean.TRUE.equals(e.get("pep")) ? "politically exposed" : "high-risk") + " customer's account");
            }
        }
        BigDecimal turnover = threshold("TURNOVER");
        if (turnover != null) {
            for (Map<String, Object> e : jdbc.queryForList("""
                    SELECT NULL::uuid AS account_id, c.id AS customer_id, sum(e.credit) AS amount, c.expected_monthly_turnover AS expected
                    FROM account_entries e JOIN accounts a ON a.id = e.account_id JOIN customers c ON c.id = a.customer_id
                    WHERE e.business_date BETWEEN date_trunc('month', CAST(:d AS date))::date AND :d AND a.currency = 'RWF'
                      AND e.code IN ('DEP', 'TRF', 'FXC') AND c.expected_monthly_turnover IS NOT NULL
                    GROUP BY c.id, c.expected_monthly_turnover
                    HAVING sum(e.credit) >= :t AND sum(e.credit) > 3 * c.expected_monthly_turnover
                       AND bool_or(e.business_date = :d AND e.credit > 0)
                    """, new MapSqlParameterSource().addValue("d", day).addValue("t", turnover))) {
                raised += raiseOncePerMonth(e, day, "Credits of " + Money.text((BigDecimal) e.get("amount")) + " RWF this month against a declared "
                        + Money.text((BigDecimal) e.get("expected")) + " RWF a month");
            }
        }
        BigDecimal pass = threshold("PASS_THROUGH");
        if (pass != null) {
            for (Map<String, Object> e : jdbc.queryForList("""
                    SELECT e.account_id, a.customer_id, sum(e.debit) AS amount,
                           (SELECT coalesce(sum(x.credit), 0) FROM account_entries x WHERE x.account_id = e.account_id
                              AND x.business_date BETWEEN CAST(:d AS date) - 2 AND :d AND x.code NOT IN ('INT', 'REV')) AS credited
                    FROM account_entries e JOIN accounts a ON a.id = e.account_id
                    WHERE e.business_date = :d AND e.debit > 0 AND e.code NOT IN ('CHG', 'ODI', 'REV') AND a.currency = 'RWF'
                    GROUP BY e.account_id, a.customer_id
                    """, new MapSqlParameterSource().addValue("d", day))) {
                BigDecimal out = (BigDecimal) e.get("amount");
                BigDecimal in = (BigDecimal) e.get("credited");
                if (in.compareTo(pass) >= 0 && out.compareTo(in.multiply(new BigDecimal("0.9"))) >= 0) {
                    raised += raise("PASS_THROUGH", e, day, Money.text(in) + " RWF credited in the last three days and " + Money.text(out)
                            + " RWF taken out today");
                }
            }
        }
        return raised;
    }

    private int raise(String rule, Map<String, Object> e, LocalDate day, String details) {
        return jdbc.update("""
                INSERT INTO aml_alerts (id, number, rule, customer_id, account_id, business_date, amount, details)
                SELECT :id, 'AML' || nextval('aml_alert_seq'), :rule, :c, :a, :d, :amount, :details
                WHERE NOT EXISTS (SELECT 1 FROM aml_alerts WHERE rule = :rule AND account_id IS NOT DISTINCT FROM :a AND business_date = :d
                                  AND customer_id = :c)
                """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("rule", rule).addValue("c", e.get("customer_id"))
                .addValue("a", e.get("account_id")).addValue("d", day).addValue("amount", e.get("amount"))
                .addValue("details", details.length() > 400 ? details.substring(0, 400) : details));
    }

    private int raiseOncePerMonth(Map<String, Object> e, LocalDate day, String details) {
        Integer already = jdbc.queryForObject("""
                SELECT count(*) FROM aml_alerts WHERE rule = 'TURNOVER' AND customer_id = :c AND business_date >= date_trunc('month', CAST(:d AS date))::date
                """, new MapSqlParameterSource().addValue("c", e.get("customer_id")).addValue("d", day), Integer.class);
        return already != null && already > 0 ? 0 : raise("TURNOVER", e, day, details);
    }

    // ---- alerts --------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> alerts(String status, UUID customer) {
        return jdbc.queryForList("""
                SELECT x.id, x.number, x.rule, r.name AS rule_name, x.business_date, x.amount, x.details, x.status, x.outcome_note, x.str_reference,
                       x.decided_at, s.full_name AS decided_by, c.id AS customer_id, c.number AS customer_number, c.display_name AS customer,
                       c.risk_rating, c.pep, a.id AS account_id, a.number AS account_number
                FROM aml_alerts x JOIN aml_rules r ON r.code = x.rule JOIN customers c ON c.id = x.customer_id
                LEFT JOIN accounts a ON a.id = x.account_id LEFT JOIN staff s ON s.id = x.decided_by
                WHERE (CAST(:s AS text) IS NULL OR x.status = :s) AND (CAST(:c AS uuid) IS NULL OR x.customer_id = :c)
                ORDER BY x.status = 'OPEN' DESC, x.business_date DESC, x.number DESC LIMIT 500
                """, new MapSqlParameterSource().addValue("s", status == null || status.isBlank() ? null : status).addValue("c", customer));
    }

    public record DecisionIn(String outcome, String note, String strReference) {}

    @Transactional
    public void decide(UUID alert, DecisionIn in, StaffPrincipal by) {
        String outcome = in.outcome() == null ? "" : in.outcome().trim().toUpperCase(Locale.ROOT);
        if (!outcome.equals("CLOSED") && !outcome.equals("REPORTED")) {
            throw ApiException.invalid("invalid", "outcome");
        }
        if (in.note() == null || in.note().isBlank() || in.note().length() > 400) {
            throw ApiException.invalid("required", "note");
        }
        String ref = in.strReference() == null ? null : in.strReference().trim();
        if (outcome.equals("REPORTED") && (ref == null || ref.isEmpty() || ref.length() > 60)) {
            throw ApiException.invalid("str_reference_required", "str_reference");
        }
        int n = jdbc.update("""
                UPDATE aml_alerts SET status = :o, outcome_note = :n, str_reference = :r, decided_by = :by, decided_at = now()
                WHERE id = :id AND status = 'OPEN'
                """, new MapSqlParameterSource().addValue("o", outcome).addValue("n", in.note().trim()).addValue("r", ref)
                .addValue("by", by.id()).addValue("id", alert));
        if (n == 0) {
            throw ApiException.conflict("alert_not_open");
        }
        audit.record("aml.alert_" + outcome.toLowerCase(Locale.ROOT), "aml_alert", alert, Map.of("note", in.note().trim()));
    }

    /** Cash transactions at or above the large-cash threshold between two days (the FIU's cash transaction report). */
    public Map<String, Object> cashReport(LocalDate from, LocalDate to) {
        BigDecimal t = jdbc.queryForObject("SELECT threshold FROM aml_rules WHERE code = 'LARGE_CASH'", Map.of(), BigDecimal.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("threshold", t);
        out.put("rows", jdbc.queryForList("""
                SELECT e.business_date, j.ref, CASE e.code WHEN 'DEP' THEN 'Deposit' ELSE 'Withdrawal' END AS kind, greatest(e.debit, e.credit) AS amount,
                       a.number AS account_number, c.number AS customer_number, c.display_name AS customer, c.id_type, c.id_number
                FROM account_entries e JOIN accounts a ON a.id = e.account_id JOIN customers c ON c.id = a.customer_id
                JOIN journal_entries j ON j.id = e.journal_id
                WHERE e.business_date BETWEEN :f AND :t AND e.code IN ('DEP', 'WDL') AND greatest(e.debit, e.credit) >= :x
                ORDER BY e.business_date, j.ref
                """, new MapSqlParameterSource().addValue("f", from).addValue("t", to).addValue("x", t)));
        return out;
    }

    // ---- KYC review ----------------------------------------------------------------------------------------------

    /** Active customers whose review is due within {@code withinDays} (or overdue), the most overdue first. */
    public List<Map<String, Object>> reviewQueue(int withinDays) {
        LocalDate today = days.current().date();
        return jdbc.queryForList("""
                SELECT c.id, c.number, c.display_name, c.type, c.risk_rating, c.pep, c.kyc_review_due, c.last_kyc_review, b.code AS branch_code,
                       (c.kyc_review_due < :today) AS overdue,
                       (SELECT count(*) FROM aml_alerts x WHERE x.customer_id = c.id AND x.status = 'OPEN') AS open_alerts
                FROM customers c JOIN branches b ON b.id = c.branch_id
                WHERE c.status = 'ACTIVE' AND c.kyc_review_due IS NOT NULL AND c.kyc_review_due <= :until
                ORDER BY c.kyc_review_due, c.number LIMIT 500
                """, new MapSqlParameterSource().addValue("today", today).addValue("until", today.plusDays(withinDays)));
    }

    public record ReviewIn(String note) {}

    @Transactional
    public Map<String, Object> review(UUID customer, ReviewIn in, StaffPrincipal by) {
        if (in.note() == null || in.note().isBlank() || in.note().length() > 400) {
            throw ApiException.invalid("required", "note");
        }
        List<Map<String, Object>> c = jdbc.queryForList("SELECT status, risk_rating FROM customers WHERE id = :id FOR UPDATE", Map.of("id", customer));
        if (c.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!"ACTIVE".equals(c.get(0).get("status"))) {
            throw ApiException.conflict("customer_not_active");
        }
        String risk = (String) c.get(0).get("risk_rating");
        LocalDate today = days.current().date();
        LocalDate next = new CustomerRisk.Rating(risk, List.of()).reviewDue(today);
        jdbc.update("UPDATE customers SET last_kyc_review = :t, kyc_review_due = :n WHERE id = :id",
                new MapSqlParameterSource().addValue("t", today).addValue("n", next).addValue("id", customer));
        jdbc.update("""
                INSERT INTO kyc_reviews (customer_id, reviewed_on, risk_rating, next_due, note, reviewed_by) VALUES (:c, :t, :r, :n, :note, :by)
                """, new MapSqlParameterSource().addValue("c", customer).addValue("t", today).addValue("r", risk).addValue("n", next)
                .addValue("note", in.note().trim()).addValue("by", by.id()));
        audit.record("customer.kyc_reviewed", "customer", customer, Map.of("next_due", next.toString()));
        return Map.of("next_due", next);
    }

    public List<Map<String, Object>> reviews(UUID customer) {
        return jdbc.queryForList("""
                SELECT k.reviewed_on, k.risk_rating, k.next_due, k.note, s.full_name AS reviewed_by FROM kyc_reviews k JOIN staff s ON s.id = k.reviewed_by
                WHERE k.customer_id = :c ORDER BY k.id DESC
                """, Map.of("c", customer));
    }
}
