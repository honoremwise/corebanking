package rw.corebanking.cob;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.EndOfDayJob;
import rw.corebanking.common.Money;
import rw.corebanking.product.ProductService;

/**
 * Close-of-business jobs for accounts, run for every calendar day from the day being closed up to (not including)
 * the next working day, so weekends and holidays are counted:
 * <ol>
 * <li>holds whose end date has come are released;</li>
 * <li>interest accrues daily (actual/365) and is added to the balance at each month end;</li>
 * <li>fixed deposits that mature are paid out (principal and interest) or rolled over;</li>
 * <li>monthly charges are taken at each month end;</li>
 * <li>accounts without customer activity for longer than their product allows become dormant.</li>
 * </ol>
 * Postings are booked on the day being closed; the system is their maker.
 */
@Configuration
public class AccountJobs {

    static final int ACCOUNTS_PER_ENTRY = 400;
    static final BigDecimal DAYS_A_YEAR = new BigDecimal("365");

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final AuditService audit;
    private final rw.corebanking.fx.Rates rates;
    private final rw.corebanking.tax.WithholdingTax tax;

    public AccountJobs(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, AuditService audit, rw.corebanking.fx.Rates rates,
                       rw.corebanking.tax.WithholdingTax tax) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.audit = audit;
        this.rates = rates;
        this.tax = tax;
    }

    static boolean monthEnd(LocalDate d) {
        return d.plusDays(1).getMonthValue() != d.getMonthValue();
    }

    private static EndOfDayJob job(String name, int order, java.util.function.BiFunction<LocalDate, LocalDate, String> run) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public int order() {
                return order;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                return run.apply(closing, next);
            }
        };
    }

    @Bean
    public EndOfDayJob holdExpiryJob() {
        return job("Holds", 5, (closing, next) -> {
            int n = jdbc.update("""
                    UPDATE holds SET status = 'RELEASED', released_at = now(), released_by = :by WHERE status = 'ACTIVE' AND until_date <= :d
                    """, new MapSqlParameterSource().addValue("d", next).addValue("by", AccountLedger.SYSTEM));
            return n + " released";
        });
    }

    @Bean
    public EndOfDayJob interestJob() {
        return job("Interest", 10, (closing, next) -> {
            int accrued = 0;
            int capitalised = 0;
            for (LocalDate d = closing; d.isBefore(next); d = d.plusDays(1)) {
                accrued = jdbc.update("""
                        UPDATE accounts a SET accrued_interest = a.accrued_interest
                            + round(interest_a_year(p.id, p.tier_method, a.interest_rate, p.interest_rate, a.balance) / 365, 6)
                        FROM products p
                        WHERE p.id = a.product_id AND a.status IN ('ACTIVE', 'DORMANT') AND a.balance > 0
                          AND (coalesce(a.interest_rate, p.interest_rate) > 0 OR (a.interest_rate IS NULL AND p.tier_method <> 'NONE'))
                          AND p.capitalise <> 'NONE'
                          AND (a.maturity_date IS NULL OR :d < a.maturity_date)
                        """, Map.of("d", d));
                if (monthEnd(d)) {
                    capitalised += capitalise(closing, d);
                }
            }
            return accrued + " accounts accrued daily, " + capitalised + " credited with interest";
        });
    }

    /** Month end: each monthly product's interest so far is added to its accounts (whole francs and cents; the rest carries on). */
    private int capitalise(LocalDate closing, LocalDate monthEnd) {
        List<Map<String, Object>> products = jdbc.queryForList(
                "SELECT id, interest_gl_id, code, currency FROM products WHERE capitalise = 'MONTHLY' AND interest_gl_id IS NOT NULL", Map.of());
        int n = 0;
        for (Map<String, Object> p : products) {
            List<Map<String, Object>> due = jdbc.queryForList("""
                    SELECT id, branch_id, trunc(accrued_interest, 2) AS amount FROM accounts
                    WHERE product_id = :p AND status IN ('ACTIVE', 'DORMANT') AND accrued_interest >= 0.01 ORDER BY id
                    """, Map.of("p", p.get("id")));
            for (int i = 0; i < due.size(); i += ACCOUNTS_PER_ENTRY) {
                List<Map<String, Object>> chunk = due.subList(i, Math.min(due.size(), i + ACCOUNTS_PER_ENTRY));
                List<Leg> legs = new ArrayList<>();
                BigDecimal total = BigDecimal.ZERO;
                BigDecimal net = BigDecimal.ZERO;
                String currency = ((String) p.get("currency")).trim();
                Map<UUID, BigDecimal[]> taxed = new java.util.LinkedHashMap<>();
                for (Map<String, Object> a : chunk) {
                    BigDecimal amount = (BigDecimal) a.get("amount");
                    BigDecimal wht = tax.on((UUID) a.get("id"), amount);
                    legs.add(Leg.credit((UUID) a.get("id"), amount.subtract(wht), "Interest to " + monthEnd
                            + (wht.signum() > 0 ? " (" + Money.text(amount) + " less " + Money.text(wht) + " withholding tax)" : "")));
                    total = total.add(amount);
                    net = net.add(amount.subtract(wht));
                    taxed.put((UUID) a.get("id"), new BigDecimal[] {amount, wht});
                }
                BigDecimal grossBase = rates.toBase(currency, total, closing);
                BigDecimal taxBase = grossBase.subtract(rates.toBase(currency, net, closing));
                List<GlLeg> gls = new ArrayList<>(List.of(new GlLeg((UUID) p.get("interest_gl_id"), grossBase, null, null)));
                if (taxBase.signum() > 0) {
                    gls.add(new GlLeg(tax.gl(), null, taxBase, "Withholding tax on interest to " + monthEnd));
                }
                var e = ledger.book(new Booking("Interest to " + monthEnd + " (" + p.get("code") + ")", "INT", "INTEREST", null,
                        (UUID) chunk.get(0).get("branch_id"), AccountLedger.SYSTEM, null, null, legs, gls, false, closing));
                for (Map.Entry<UUID, BigDecimal[]> t : taxed.entrySet()) {
                    tax.record(t.getKey(), e.id(), closing, currency, t.getValue()[0], t.getValue()[1], rates.toBase(currency, t.getValue()[1], closing));
                }
                for (Map<String, Object> a : chunk) {
                    jdbc.update("UPDATE accounts SET accrued_interest = accrued_interest - :x WHERE id = :id",
                            new MapSqlParameterSource().addValue("x", a.get("amount")).addValue("id", a.get("id")));
                }
                n += chunk.size();
            }
        }
        return n;
    }

    @Bean
    public EndOfDayJob maturityJob() {
        return job("Fixed deposits", 20, (closing, next) -> {
            List<Map<String, Object>> due = jdbc.queryForList("""
                    SELECT a.id, a.number, a.branch_id, a.balance, a.currency, trunc(a.accrued_interest, 2) AS interest, a.maturity_date,
                           a.maturity_instruction, a.payout_account_id, p.interest_gl_id, p.term_days, p.interest_rate AS product_rate,
                           (SELECT status FROM accounts x WHERE x.id = a.payout_account_id) AS payout_status
                    FROM accounts a JOIN products p ON p.id = a.product_id
                    WHERE p.line = 'FIXED_DEPOSIT' AND a.status = 'ACTIVE' AND a.maturity_date <= :next ORDER BY a.maturity_date, a.id
                    """, Map.of("next", next));
            int paid = 0;
            int rolled = 0;
            int waiting = 0;
            for (Map<String, Object> d : due) {
                UUID id = (UUID) d.get("id");
                BigDecimal interest = (BigDecimal) d.get("interest");
                BigDecimal principal = (BigDecimal) d.get("balance");
                UUID interestGl = (UUID) d.get("interest_gl_id");
                boolean rollOver = "ROLL_OVER".equals(d.get("maturity_instruction"));
                String payoutStatus = (String) d.get("payout_status");
                if (!rollOver && !"ACTIVE".equals(payoutStatus) && !"DORMANT".equals(payoutStatus)) {
                    waiting++;
                    audit.record(AccountLedger.SYSTEM, "system", "deposit.payout_waiting", "account", id, Map.of("number", d.get("number")));
                    continue;  // the payout account cannot receive: the deposit waits (and stops earning)
                }
                List<Leg> legs = new ArrayList<>();
                List<GlLeg> gl = new ArrayList<>();
                BigDecimal wht = BigDecimal.ZERO;
                String ccy = ((String) d.get("currency")).trim();
                BigDecimal whtBase = BigDecimal.ZERO;
                if (interest.signum() > 0 && interestGl != null) {
                    wht = tax.on(id, interest);
                    legs.add(Leg.credit(id, interest.subtract(wht), "Interest to maturity " + d.get("maturity_date")
                            + (wht.signum() > 0 ? " (less " + Money.text(wht) + " withholding tax)" : "")));
                    // Interest expense and tax are RWF ledgers: a foreign deposit's interest is valued at the day's mid rate.
                    BigDecimal grossBase = rates.toBase(ccy, interest, closing);
                    whtBase = grossBase.subtract(rates.toBase(ccy, interest.subtract(wht), closing));
                    gl.add(new GlLeg(interestGl, grossBase, null, "Deposit interest " + d.get("number")));
                    if (whtBase.signum() > 0) {
                        gl.add(new GlLeg(tax.gl(), null, whtBase, "Withholding tax on deposit " + d.get("number")));
                    }
                }
                BigDecimal netInterest = interest.subtract(wht);
                if (rollOver) {
                    if (!legs.isEmpty()) {
                        var e = ledger.book(new Booking("Deposit " + d.get("number") + " rolled over", "FDM", "DEPOSIT", null,
                                (UUID) d.get("branch_id"), AccountLedger.SYSTEM, null, null, legs, gl, false, closing));
                        tax.record(id, e.id(), closing, ccy, interest, wht, whtBase);
                    }
                    LocalDate maturity = ((java.sql.Date) d.get("maturity_date")).toLocalDate();
                    jdbc.update("""
                            UPDATE accounts SET accrued_interest = accrued_interest - :i, principal = balance, interest_rate = :rate,
                                maturity_date = :m WHERE id = :id
                            """, new MapSqlParameterSource().addValue("i", interest).addValue("rate", d.get("product_rate"))
                            .addValue("m", maturity.plusDays(((Number) d.get("term_days")).longValue())).addValue("id", id));
                    rolled++;
                } else {
                    BigDecimal total = principal.add(interest.signum() > 0 && interestGl != null ? netInterest : BigDecimal.ZERO);
                    legs.add(Leg.debit(id, total, "Paid out at maturity"));
                    legs.add(Leg.credit((UUID) d.get("payout_account_id"), total, "Deposit " + d.get("number") + " matured"));
                    var e = ledger.book(new Booking("Deposit " + d.get("number") + " matured", "FDM", "DEPOSIT", null, (UUID) d.get("branch_id"),
                            AccountLedger.SYSTEM, null, null, legs, gl, false, closing));
                    tax.record(id, e.id(), closing, ccy, interest, wht, whtBase);
                    jdbc.update("UPDATE accounts SET status = 'CLOSED', closed_on = :d, accrued_interest = 0 WHERE id = :id",
                            new MapSqlParameterSource().addValue("d", closing).addValue("id", id));
                    paid++;
                }
            }
            return paid + " paid out, " + rolled + " rolled over" + (waiting > 0 ? ", " + waiting + " waiting (payout account closed)" : "");
        });
    }

    @Bean
    public EndOfDayJob monthlyChargesJob() {
        return job("Monthly charges", 30, (closing, next) -> {
            int taken = 0;
            int short_ = 0;
            for (LocalDate d = closing; d.isBefore(next); d = d.plusDays(1)) {
                if (!monthEnd(d)) {
                    continue;
                }
                List<Map<String, Object>> due = jdbc.queryForList("""
                        SELECT a.id, a.number, a.branch_id, a.balance, a.currency, c.code, c.name, c.flat_amount, c.percent, c.min_amount, c.max_amount,
                               c.income_gl_id
                        FROM accounts a JOIN product_charges pc ON pc.product_id = a.product_id JOIN charges c ON c.id = pc.charge_id
                        WHERE a.status = 'ACTIVE' AND c.active AND c.kind = 'MONTHLY' ORDER BY a.id, c.code
                        """, Map.of());
                for (Map<String, Object> c : due) {
                    BigDecimal balance = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = :id", Map.of("id", c.get("id")), BigDecimal.class);
                    String ccy = ((String) c.get("currency")).trim();
                    BigDecimal fee = ProductService.feeIn(rates, ccy, c, balance, closing);
                    if (fee.signum() <= 0) {
                        continue;
                    }
                    if (balance.compareTo(fee) < 0) {
                        short_++;
                        audit.record(AccountLedger.SYSTEM, "system", "charge.not_collected", "account", c.get("id"),
                                Map.of("charge", c.get("code"), "fee", fee.toPlainString(), "balance", balance.toPlainString(), "month_end", d.toString()));
                        continue;
                    }
                    ledger.book(new Booking(c.get("name") + " " + d.getMonth().toString().substring(0, 3) + " " + d.getYear(), "CHG", "CHARGE",
                            null, (UUID) c.get("branch_id"), AccountLedger.SYSTEM, null, null,
                            List.of(Leg.debit((UUID) c.get("id"), fee, c.get("name") + " (" + c.get("code") + ")")),
                            List.of(new GlLeg((UUID) c.get("income_gl_id"), null, rates.toBase(ccy, fee, closing), c.get("name") + " " + c.get("number"))),
                            false, closing));
                    taken++;
                }
            }
            return taken + " charged" + (short_ > 0 ? ", " + short_ + " not collected (balance too low)" : "");
        });
    }

    @Bean
    public EndOfDayJob dormancyJob() {
        return job("Dormancy", 40, (closing, next) -> {
            List<UUID> now = jdbc.query("""
                    UPDATE accounts a SET status = 'DORMANT' FROM products p
                    WHERE p.id = a.product_id AND a.status = 'ACTIVE' AND p.dormant_after_days IS NOT NULL
                      AND a.last_activity_on < CAST(:next AS date) - p.dormant_after_days
                    RETURNING a.id
                    """, Map.of("next", next), (rs, i) -> rs.getObject(1, UUID.class));
            for (UUID id : now) {
                audit.record(AccountLedger.SYSTEM, "system", "account.dormant", "account", id, Map.of());
            }
            return now.size() + " became dormant";
        });
    }

    static BigDecimal daily(BigDecimal balance, BigDecimal rate) {
        return balance.multiply(rate).divide(new BigDecimal("100"), 10, RoundingMode.HALF_UP).divide(DAYS_A_YEAR, 6, RoundingMode.HALF_UP);
    }
}
