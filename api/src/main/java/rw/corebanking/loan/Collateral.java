package rw.corebanking.loan;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.security.StaffPrincipal;

/**
 * Security taken for loans: land, buildings, vehicles, equipment, guarantees and deposits. A deposit is held as a
 * lien (a hold on the account, so it cannot be withdrawn); a guarantee names the guarantor (a customer or a name).
 * Everything is released when the loan is repaid; releasing earlier needs a credit manager's approval.
 */
@Service
public class Collateral {

    public static final String RELEASE_KIND = "COLLATERAL_RELEASE";
    static final Set<String> KINDS = Set.of("LAND", "BUILDING", "VEHICLE", "EQUIPMENT", "DEPOSIT", "GUARANTEE", "OTHER");

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final ApprovalService approvals;
    private final AuditService audit;

    public Collateral(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, ApprovalService approvals, AuditService audit) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.approvals = approvals;
        this.audit = audit;
    }

    public record In(String kind, String description, BigDecimal value, LocalDate valuedOn, String reference, UUID guarantorCustomerId,
                     String guarantorName, UUID accountId) {}

    public List<Map<String, Object>> of(UUID loan) {
        return jdbc.queryForList("""
                SELECT k.*, a.number AS account_number, g.display_name AS guarantor_customer, g.number AS guarantor_number
                FROM loan_collateral k LEFT JOIN accounts a ON a.id = k.account_id LEFT JOIN customers g ON g.id = k.guarantor_customer_id
                WHERE k.loan_id = :l ORDER BY k.created_at
                """, Map.of("l", loan));
    }

    /** Value of the security still held, and how far it covers what is owed (percent; null when nothing is owed). */
    public Map<String, Object> cover(UUID loan, BigDecimal outstanding) {
        BigDecimal value = jdbc.queryForObject("SELECT coalesce(sum(value), 0) FROM loan_collateral WHERE loan_id = :l AND status = 'ACTIVE'",
                Map.of("l", loan), BigDecimal.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("collateral_value", value);
        out.put("cover_percent", outstanding == null || outstanding.signum() == 0 ? null
                : value.multiply(new BigDecimal("100")).divide(outstanding, 1, RoundingMode.HALF_UP));
        return out;
    }

    @Transactional
    public Map<String, Object> add(UUID loan, In in, StaffPrincipal by) {
        Map<String, Object> l = jdbc.queryForList("SELECT * FROM loans WHERE id = :id FOR UPDATE", Map.of("id", loan)).stream().findFirst()
                .orElseThrow(ApiException::notFound);
        if (!Set.of("APPLIED", "ACTIVE").contains(l.get("status"))) {
            throw ApiException.conflict("loan_not_open");
        }
        String kind = in.kind() == null ? "" : in.kind().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) {
            throw ApiException.invalid("unknown_kind", "kind");
        }
        String description = in.description() == null ? "" : in.description().trim();
        if (description.isEmpty() || description.length() > 300) {
            throw ApiException.invalid("required", "description");
        }
        BigDecimal value = Money.positive(in.value(), "value");
        UUID id = UUID.randomUUID();
        UUID hold = null;
        UUID account = null;
        UUID guarantor = null;
        String guarantorName = null;
        if ("DEPOSIT".equals(kind)) {
            if (in.accountId() == null) {
                throw ApiException.invalid("required", "account_id");
            }
            Map<String, Object> a = jdbc.queryForList("SELECT * FROM accounts WHERE id = :id", Map.of("id", in.accountId())).stream().findFirst()
                    .orElseThrow(() -> ApiException.invalid("unknown_account", "account_id"));
            if (!"ACTIVE".equals(a.get("status"))) {
                throw ApiException.invalid("account_not_active", "account_id");
            }
            if (!"RWF".equals(String.valueOf(a.get("currency")).trim())) {
                throw ApiException.invalid("lien_rwf_only", "account_id");
            }
            if (in.accountId().equals(l.get("account_id"))) {
                throw ApiException.invalid("lien_on_loan_account", "account_id");
            }
            if (ledger.available(in.accountId()).subtract((BigDecimal) a.get("overdraft_limit")).compareTo(value) < 0) {
                throw ApiException.invalid("insufficient_funds", "value");
            }
            account = in.accountId();
            hold = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO holds (id, account_id, amount, reason, created_by) VALUES (:id, :a, :amount, :reason, :by)
                    """, new MapSqlParameterSource().addValue("id", hold).addValue("a", account).addValue("amount", value)
                    .addValue("reason", "Lien: security for loan " + l.get("number")).addValue("by", by.id()));
            if (!l.get("customer_id").equals(a.get("customer_id"))) {
                guarantor = (UUID) a.get("customer_id");
            }
        } else if ("GUARANTEE".equals(kind)) {
            if (in.guarantorCustomerId() != null) {
                Integer known = jdbc.queryForObject("SELECT count(*) FROM customers WHERE id = :id AND status = 'ACTIVE'",
                        Map.of("id", in.guarantorCustomerId()), Integer.class);
                if (known == null || known == 0) {
                    throw ApiException.invalid("unknown_customer", "guarantor_customer_id");
                }
                if (in.guarantorCustomerId().equals(l.get("customer_id"))) {
                    throw ApiException.invalid("own_guarantee", "guarantor_customer_id");
                }
                guarantor = in.guarantorCustomerId();
            } else if (in.guarantorName() == null || in.guarantorName().isBlank()) {
                throw ApiException.invalid("required", "guarantor_name");
            } else {
                guarantorName = in.guarantorName().trim();
            }
        }
        jdbc.update("""
                INSERT INTO loan_collateral (id, loan_id, kind, description, value, valued_on, reference, guarantor_customer_id, guarantor_name,
                    account_id, hold_id, created_by)
                VALUES (:id, :l, :k, :d, :v, :on, :ref, :g, :gn, :a, :h, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("l", loan).addValue("k", kind).addValue("d", description)
                .addValue("v", value).addValue("on", in.valuedOn()).addValue("ref", in.reference() == null || in.reference().isBlank() ? null
                        : in.reference().trim()).addValue("g", guarantor).addValue("gn", guarantorName).addValue("a", account)
                .addValue("h", hold).addValue("by", by.id()));
        audit.record("loan.collateral_added", "loan", loan, Map.of("kind", kind, "value", Money.text(value)));
        return Map.of("id", id);
    }

    @Transactional
    public UUID requestRelease(UUID loan, UUID id, String reason, StaffPrincipal maker) {
        Map<String, Object> k = jdbc.queryForList("""
                SELECT k.*, l.number FROM loan_collateral k JOIN loans l ON l.id = k.loan_id WHERE k.id = :id AND k.loan_id = :l
                """, Map.of("id", id, "l", loan)).stream().findFirst().orElseThrow(ApiException::notFound);
        if (!"ACTIVE".equals(k.get("status"))) {
            throw ApiException.conflict("collateral_released");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.invalid("required", "reason");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("collateral_id", id.toString());
        payload.put("loan", k.get("number"));
        payload.put("description", k.get("description"));
        payload.put("value", ((BigDecimal) k.get("value")).toPlainString());
        payload.put("reason", reason.trim());
        String s = "Release " + String.valueOf(k.get("kind")).toLowerCase(Locale.ROOT) + " security of loan " + k.get("number") + " ("
                + Money.text((BigDecimal) k.get("value")) + " RWF): " + reason.trim();
        return approvals.create(RELEASE_KIND, s.length() > 300 ? s.substring(0, 300) : s, payload, maker);
    }

    @Transactional
    public String approveRelease(JsonNode p, StaffPrincipal checker) {
        UUID id = UUID.fromString(p.get("collateral_id").asText());
        if (release(id, checker.id()) == 0) {
            throw ApiException.conflict("collateral_released");
        }
        return p.get("loan").asText();
    }

    /** Releases one item (its lien too); 0 when it was already released. */
    int release(UUID id, UUID by) {
        Map<String, Object> k = jdbc.queryForList("SELECT * FROM loan_collateral WHERE id = :id AND status = 'ACTIVE' FOR UPDATE", Map.of("id", id))
                .stream().findFirst().orElse(null);
        if (k == null) {
            return 0;
        }
        jdbc.update("UPDATE loan_collateral SET status = 'RELEASED', released_by = :by, released_at = now() WHERE id = :id",
                Map.of("id", id, "by", by));
        if (k.get("hold_id") != null) {
            jdbc.update("UPDATE holds SET status = 'RELEASED', released_at = now(), released_by = :by WHERE id = :h AND status = 'ACTIVE'",
                    Map.of("h", k.get("hold_id"), "by", by));
        }
        audit.record("loan.collateral_released", "loan", k.get("loan_id"), Map.of("collateral", id.toString()));
        return 1;
    }

    /** The loan is repaid or never went ahead: everything given for it goes back. */
    void releaseAll(UUID loan) {
        for (UUID id : jdbc.queryForList("SELECT id FROM loan_collateral WHERE loan_id = :l AND status = 'ACTIVE'", Map.of("l", loan), UUID.class)) {
            release(id, AccountLedger.SYSTEM);
        }
    }
}
