package rw.corebanking.tax;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.StaffPrincipal;

/**
 * Withholding tax on interest paid to customers: the bank's rate (bank limits) on each payment, unless the customer is
 * exempt. The tax is owed to RRA on GL 2410; each payment's tax is kept for the return. Exempting a customer (or ending
 * an exemption) is asked by customer service or compliance and approved by finance.
 */
@Service
public class WithholdingTax {

    public static final String EXEMPTION_KIND = "TAX_EXEMPTION";
    public static final String GL = "2410";

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final AuditService audit;

    public WithholdingTax(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, AuditService audit) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.audit = audit;
    }

    public BigDecimal percent() {
        return jdbc.queryForObject("SELECT withholding_tax_percent FROM bank_limits", Map.of(), BigDecimal.class);
    }

    /** The tax on {@code gross} interest paid into {@code account} (0 for an exempt customer). */
    public BigDecimal on(UUID account, BigDecimal gross) {
        Boolean exempt = jdbc.queryForObject("""
                SELECT c.tax_exempt FROM accounts a JOIN customers c ON c.id = a.customer_id WHERE a.id = :id
                """, Map.of("id", account), Boolean.class);
        if (Boolean.TRUE.equals(exempt) || gross.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        return gross.multiply(percent()).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
    }

    public UUID gl() {
        return jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = :c", Map.of("c", GL), UUID.class);
    }

    public void record(UUID account, long journal, LocalDate day, String currency, BigDecimal gross, BigDecimal tax, BigDecimal taxRwf) {
        if (tax.signum() == 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO withholding_tax (account_id, journal_id, business_date, currency, gross, tax, tax_rwf)
                VALUES (:a, :j, :d, :c, :g, :t, :r)
                """, new MapSqlParameterSource().addValue("a", account).addValue("j", journal).addValue("d", day).addValue("c", currency)
                .addValue("g", gross).addValue("t", tax).addValue("r", taxRwf));
    }

    /** Tax withheld between two business dates, by customer, for the return to RRA. */
    public Map<String, Object> report(LocalDate from, LocalDate to) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT c.number AS customer_number, c.display_name AS customer, c.tin, w.currency, sum(w.gross) AS gross, sum(w.tax) AS tax,
                       sum(w.tax_rwf) AS tax_rwf, count(*) AS payments
                FROM withholding_tax w JOIN accounts a ON a.id = w.account_id JOIN customers c ON c.id = a.customer_id
                WHERE w.business_date BETWEEN :f AND :t GROUP BY c.number, c.display_name, c.tin, w.currency ORDER BY c.number
                """, new MapSqlParameterSource().addValue("f", from).addValue("t", to));
        BigDecimal total = rows.stream().map(r -> (BigDecimal) r.get("tax_rwf")).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("rate", percent());
        out.put("rows", rows);
        out.put("total_rwf", total);
        return out;
    }

    @Transactional
    public UUID requestExemption(UUID customer, boolean exempt, String reason, StaffPrincipal maker) {
        List<Map<String, Object>> c = jdbc.queryForList("SELECT number, display_name, tax_exempt FROM customers WHERE id = :id", Map.of("id", customer));
        if (c.isEmpty()) {
            throw ApiException.notFound();
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("required", "reason");
        }
        if (Boolean.valueOf(exempt).equals(c.get(0).get("tax_exempt"))) {
            throw ApiException.conflict("no_change");
        }
        return approvals.create(EXEMPTION_KIND, (exempt ? "Exempt " : "End the tax exemption of ") + c.get(0).get("display_name") + " ("
                + c.get(0).get("number") + ") from withholding tax: " + reason.trim(),
                Map.of("customer_id", customer.toString(), "exempt", exempt, "reason", reason.trim()), maker);
    }

    @Transactional
    public String approveExemption(JsonNode p) {
        UUID id = UUID.fromString(p.get("customer_id").asText());
        boolean exempt = p.get("exempt").asBoolean();
        jdbc.update("UPDATE customers SET tax_exempt = :e WHERE id = :id", Map.of("e", exempt, "id", id));
        audit.record("customer.tax_exempt", "customer", id, Map.of("exempt", exempt, "reason", p.get("reason").asText()));
        return id.toString();
    }
}
