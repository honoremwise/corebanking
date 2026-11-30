package rw.corebanking.credit;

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
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.security.StaffPrincipal;

/**
 * Overdrafts on current accounts and the bank's limits. A credit officer asks for a limit (an amount, a rate and an
 * expiry, at most a year away; a limit of 0 cancels it); a credit manager approves. The customer may then go below zero
 * down to the limit. Debit interest accrues daily on the overdrawn balance (actual/365) and is charged at month end to
 * 4010. At expiry the limit falls to 0; what is still drawn becomes an excess, dated from the first day over the limit.
 * Finance changes the bank's limits (transfer and cash authorisation, single obligor) with a second finance officer.
 */
@Service
public class OverdraftService {

    public static final String OVERDRAFT_KIND = "OVERDRAFT";
    public static final String LIMITS_KIND = "BANK_LIMITS";
    static final BigDecimal DAYS_A_YEAR = new BigDecimal("365");

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;
    private final Exposure exposure;

    public OverdraftService(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, ApprovalService approvals, BusinessDateService days,
                            AuditService audit, Exposure exposure) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
        this.exposure = exposure;
    }

    // ---- overdrafts ----------------------------------------------------------------------------------------------

    public record OverdraftIn(BigDecimal limit, BigDecimal rate, LocalDate expiry, String reason) {}

    @Transactional
    public UUID request(UUID account, OverdraftIn in, StaffPrincipal maker) {
        Map<String, Object> a = account(account);
        if (!"ACTIVE".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_active");
        }
        if (!"CURRENT".equals(a.get("line"))) {
            throw ApiException.conflict("overdrafts_on_current_accounts");
        }
        if (!"RWF".equals(((String) a.get("currency")).trim())) {
            throw ApiException.conflict("rwf_accounts_only");
        }
        if (in.limit() == null || in.limit().signum() < 0 || in.limit().compareTo(Money.MAX) > 0 || in.limit().stripTrailingZeros().scale() > 2) {
            throw ApiException.invalid("invalid_amount", "limit");
        }
        BigDecimal limit = in.limit().setScale(2, RoundingMode.UNNECESSARY);
        LocalDate today = days.current().date();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("account_id", account.toString());
        p.put("limit", limit.toPlainString());
        if (limit.signum() > 0) {
            if (in.rate() == null || in.rate().signum() < 0 || in.rate().compareTo(new BigDecimal("100")) > 0) {
                throw ApiException.invalid("invalid", "rate");
            }
            if (in.expiry() == null || !in.expiry().isAfter(today) || in.expiry().isAfter(today.plusYears(1))) {
                throw ApiException.invalid("expiry_within_a_year", "expiry");
            }
            exposure.check((UUID) a.get("customer_id"), limit.subtract((BigDecimal) a.get("overdraft_limit")));
            p.put("rate", in.rate().toPlainString());
            p.put("expiry", in.expiry().toString());
        }
        p.put("reason", in.reason() == null ? null : in.reason().trim());
        String summary = limit.signum() == 0 ? "Cancel the overdraft on " + a.get("number")
                : "Overdraft of " + Money.text(limit) + " RWF on " + a.get("number") + " (" + a.get("customer") + ") at " + in.rate().toPlainString()
                + "% until " + in.expiry();
        return approvals.create(OVERDRAFT_KIND, summary.length() > 300 ? summary.substring(0, 300) : summary, p, maker);
    }

    @Transactional
    public String approve(JsonNode p) {
        UUID account = UUID.fromString(p.get("account_id").asText());
        Map<String, Object> a = account(account);
        if (!"ACTIVE".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_active");
        }
        BigDecimal limit = new BigDecimal(p.get("limit").asText());
        exposure.check((UUID) a.get("customer_id"), limit.subtract((BigDecimal) a.get("overdraft_limit")));
        boolean cancel = limit.signum() == 0;
        jdbc.update("""
                UPDATE accounts SET overdraft_limit = :l, overdraft_rate = CASE WHEN :cancel THEN overdraft_rate ELSE CAST(:r AS numeric) END,
                    overdraft_expiry = CAST(:e AS date) WHERE id = :id
                """, new MapSqlParameterSource().addValue("l", limit).addValue("cancel", cancel)
                .addValue("r", cancel ? null : new BigDecimal(p.get("rate").asText()))
                .addValue("e", cancel ? null : LocalDate.parse(p.get("expiry").asText())).addValue("id", account));
        audit.record(cancel ? "overdraft.cancelled" : "overdraft.granted", "account", account,
                Map.of("number", a.get("number"), "limit", Money.text(limit)));
        return (String) a.get("number");
    }

    public List<Map<String, Object>> list() {
        return jdbc.queryForList("""
                SELECT a.id, a.number, a.balance, a.overdraft_limit, a.overdraft_rate, a.overdraft_expiry, a.excess_since,
                       round(a.accrued_debit_interest, 2) AS accrued_debit_interest, greatest(-a.balance, 0)::numeric(20,2) AS drawn,
                       greatest(-a.balance - a.overdraft_limit, 0)::numeric(20,2) AS excess, c.display_name AS customer, c.number AS customer_number, c.id AS customer_id
                FROM accounts a JOIN customers c ON c.id = a.customer_id
                WHERE a.overdraft_limit > 0 OR a.balance < 0 ORDER BY a.excess_since NULLS LAST, a.number
                """, Map.of());
    }

    // ---- close of business ---------------------------------------------------------------------------------------

    /** Debit interest for one day on every overdrawn account. */
    int accrue(LocalDate day) {
        return jdbc.update("""
                UPDATE accounts SET accrued_debit_interest = accrued_debit_interest + round(-balance * overdraft_rate / 100 / 365, 6)
                WHERE balance < 0 AND coalesce(overdraft_rate, 0) > 0 AND status IN ('ACTIVE', 'DORMANT')
                """, Map.of());
    }

    /** Month end: the debit interest so far is taken from each account (whole cents; the rest carries on). */
    int charge(LocalDate closing, LocalDate monthEnd) {
        List<Map<String, Object>> due = jdbc.queryForList("""
                SELECT id, number, branch_id, trunc(accrued_debit_interest, 2) AS amount FROM accounts
                WHERE accrued_debit_interest >= 0.01 AND status IN ('ACTIVE', 'DORMANT') ORDER BY number
                """, Map.of());
        UUID income = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '4010'", Map.of(), UUID.class);
        for (Map<String, Object> a : due) {
            BigDecimal amount = (BigDecimal) a.get("amount");
            String n = "Overdraft interest to " + monthEnd;
            ledger.book(new Booking(n, "ODI", "INTEREST", null, (UUID) a.get("branch_id"), AccountLedger.SYSTEM, null, null,
                    List.of(Leg.debit((UUID) a.get("id"), amount, n)), List.of(new GlLeg(income, null, amount, n)), false, closing));
            jdbc.update("UPDATE accounts SET accrued_debit_interest = accrued_debit_interest - :x WHERE id = :id",
                    new MapSqlParameterSource().addValue("x", amount).addValue("id", a.get("id")));
        }
        return due.size();
    }

    /** Limits whose last day has passed fall to 0 (a limit can be used up to and including its expiry date). */
    int expire(LocalDate day) {
        List<Map<String, Object>> ending = jdbc.queryForList(
                "SELECT id, number FROM accounts WHERE overdraft_limit > 0 AND overdraft_expiry < :d", Map.of("d", day));
        for (Map<String, Object> a : ending) {
            jdbc.update("UPDATE accounts SET overdraft_limit = 0 WHERE id = :id", Map.of("id", a.get("id")));
            audit.record("overdraft.expired", "account", a.get("id").toString(), Map.of("number", a.get("number")));
        }
        return ending.size();
    }

    /** Accounts drawn past their limit get the day it started; back within it, it is cleared. */
    int excesses(LocalDate day) {
        jdbc.update("UPDATE accounts SET excess_since = NULL WHERE excess_since IS NOT NULL AND balance >= -overdraft_limit", Map.of());
        return jdbc.update("UPDATE accounts SET excess_since = :d WHERE excess_since IS NULL AND balance < -overdraft_limit",
                Map.of("d", day));
    }

    // ---- bank limits ---------------------------------------------------------------------------------------------

    public record LimitsIn(BigDecimal transferAuthoriseAbove, BigDecimal cashAuthoriseAbove, BigDecimal singleObligorLimit,
                           BigDecimal withholdingTaxPercent) {}

    public Map<String, Object> limits() {
        return jdbc.queryForMap("SELECT transfer_authorise_above, cash_authorise_above, single_obligor_limit, withholding_tax_percent FROM bank_limits",
                Map.of());
    }

    @Transactional
    public UUID requestLimits(LimitsIn in, StaffPrincipal maker) {
        BigDecimal transfer = Money.positive(in.transferAuthoriseAbove(), "transfer_authorise_above");
        BigDecimal cash = Money.positive(in.cashAuthoriseAbove(), "cash_authorise_above");
        BigDecimal obligor = Money.positive(in.singleObligorLimit(), "single_obligor_limit");
        BigDecimal wht = in.withholdingTaxPercent() == null
                ? jdbc.queryForObject("SELECT withholding_tax_percent FROM bank_limits", Map.of(), BigDecimal.class) : in.withholdingTaxPercent();
        if (wht.signum() < 0 || wht.compareTo(new BigDecimal("50")) > 0 || wht.stripTrailingZeros().scale() > 2) {
            throw ApiException.invalid("invalid", "withholding_tax_percent");
        }
        Map<String, Object> p = Map.of("transfer_authorise_above", transfer.toPlainString(), "cash_authorise_above", cash.toPlainString(),
                "single_obligor_limit", obligor.toPlainString(), "withholding_tax_percent", wht.toPlainString());
        return approvals.create(LIMITS_KIND, "Bank limits: transfers authorised above " + Money.text(transfer) + ", cash above " + Money.text(cash)
                + ", single obligor " + Money.text(obligor) + " RWF, withholding tax " + wht.toPlainString() + "%", p, maker);
    }

    @Transactional
    public String approveLimits(JsonNode p) {
        jdbc.update("""
                UPDATE bank_limits SET transfer_authorise_above = :t, cash_authorise_above = :c, single_obligor_limit = :o, withholding_tax_percent = :w
                """, new MapSqlParameterSource().addValue("t", new BigDecimal(p.get("transfer_authorise_above").asText()))
                .addValue("w", new BigDecimal(p.get("withholding_tax_percent").asText()))
                .addValue("c", new BigDecimal(p.get("cash_authorise_above").asText()))
                .addValue("o", new BigDecimal(p.get("single_obligor_limit").asText())));
        audit.record("bank_limits.changed", "bank_limits", "bank", Map.of());
        return "limits";
    }

    private Map<String, Object> account(UUID id) {
        return jdbc.queryForList("""
                SELECT a.*, p.line, c.display_name AS customer FROM accounts a JOIN products p ON p.id = a.product_id
                JOIN customers c ON c.id = a.customer_id WHERE a.id = :id
                """, Map.of("id", id)).stream().findFirst().orElseThrow(ApiException::notFound);
    }
}
