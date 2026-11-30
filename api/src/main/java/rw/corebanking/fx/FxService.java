package rw.corebanking.fx;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.StaffPrincipal;

/**
 * Exchange rates and currency exchange. Finance enters the day's buy, mid and sell rates; a second finance officer
 * approves them. A customer can exchange between two of the bank's accounts in different currencies: the bank buys
 * the currency it receives at its buy rate and sells the currency it pays at its sell rate (a cross goes through RWF);
 * the margin against mid is foreign exchange income (4200). Above the bank's transfer limit (in RWF), a branch manager
 * approves first. Close of business revalues each currency position at the day's mid rate (4300).
 */
@Service
public class FxService {

    public static final String RATES_KIND = "FX_RATES";
    public static final String EXCHANGE_KIND = "FX_EXCHANGE";

    private final NamedParameterJdbcTemplate jdbc;
    private final Rates rates;
    private final AccountLedger ledger;
    private final ApprovalService approvals;
    private final AuditService audit;

    public FxService(NamedParameterJdbcTemplate jdbc, Rates rates, AccountLedger ledger, ApprovalService approvals, AuditService audit) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.ledger = ledger;
        this.approvals = approvals;
        this.audit = audit;
    }

    // ---- rates ---------------------------------------------------------------------------------------------------

    public record RateIn(String currency, BigDecimal buy, BigDecimal mid, BigDecimal sell) {}

    public record RatesIn(LocalDate effectiveOn, List<RateIn> rates) {}

    public List<Map<String, Object>> currencies() {
        LocalDate today = rates.today();
        return jdbc.queryForList("""
                SELECT c.code, c.name, c.active, r.buy, r.mid, r.sell, r.effective_on
                FROM currencies c LEFT JOIN LATERAL (SELECT * FROM exchange_rates x WHERE x.currency = c.code AND x.effective_on <= :d
                                                     ORDER BY x.effective_on DESC, x.id DESC LIMIT 1) r ON true
                ORDER BY c.code = :base DESC, c.code
                """, new MapSqlParameterSource().addValue("d", today).addValue("base", rates.base()));
    }

    public List<Map<String, Object>> history(String currency) {
        return jdbc.queryForList("""
                SELECT r.effective_on, r.buy, r.mid, r.sell, m.full_name AS entered_by, c.full_name AS approved_by, r.created_at
                FROM exchange_rates r JOIN staff m ON m.id = r.created_by JOIN staff c ON c.id = r.approved_by
                WHERE r.currency = :c ORDER BY r.effective_on DESC, r.id DESC LIMIT 60
                """, Map.of("c", currency == null ? "" : currency.toUpperCase(Locale.ROOT)));
    }

    @Transactional
    public UUID requestRates(RatesIn in, StaffPrincipal maker) {
        if (in.rates() == null || in.rates().isEmpty()) {
            throw ApiException.invalid("required", "rates");
        }
        LocalDate today = rates.today();
        LocalDate effective = in.effectiveOn() == null ? today : in.effectiveOn();
        if (effective.isBefore(today)) {
            throw ApiException.invalid("not_in_the_past", "effective_on");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        StringBuilder summary = new StringBuilder("Exchange rates from " + effective + ":");
        for (int i = 0; i < in.rates().size(); i++) {
            RateIn r = in.rates().get(i);
            String field = "rates." + i;
            String c = r.currency() == null ? "" : r.currency().trim().toUpperCase(Locale.ROOT);
            Integer known = jdbc.queryForObject("SELECT count(*) FROM currencies WHERE code = :c AND active", Map.of("c", c), Integer.class);
            if (known == null || known == 0 || !rates.foreign(c)) {
                throw ApiException.invalid("unknown_currency", field + ".currency");
            }
            for (BigDecimal v : new BigDecimal[] {r.buy(), r.mid(), r.sell()}) {
                if (v == null || v.signum() <= 0 || v.scale() > 6 || v.compareTo(new BigDecimal("100000000")) > 0) {
                    throw ApiException.invalid("invalid_rate", field);
                }
            }
            if (r.buy().compareTo(r.mid()) > 0 || r.mid().compareTo(r.sell()) > 0) {
                throw ApiException.invalid("buy_mid_sell_order", field);
            }
            rows.add(Map.of("currency", c, "buy", r.buy().toPlainString(), "mid", r.mid().toPlainString(), "sell", r.sell().toPlainString()));
            summary.append(' ').append(c).append(' ').append(r.buy().toPlainString()).append('/').append(r.mid().toPlainString())
                    .append('/').append(r.sell().toPlainString());
        }
        String text = summary.length() > 300 ? summary.substring(0, 300) : summary.toString();
        return approvals.create(RATES_KIND, text, Map.of("effective_on", effective.toString(), "rates", rows), maker);
    }

    @Transactional
    public String approveRates(JsonNode p, UUID maker, StaffPrincipal checker) {
        LocalDate effective = LocalDate.parse(p.get("effective_on").asText());
        for (JsonNode r : p.get("rates")) {
            jdbc.update("""
                    INSERT INTO exchange_rates (currency, effective_on, buy, mid, sell, created_by, approved_by) VALUES (:c, :d, :b, :m, :s, :by, :ok)
                    """, new MapSqlParameterSource().addValue("c", r.get("currency").asText()).addValue("d", effective)
                    .addValue("b", new BigDecimal(r.get("buy").asText())).addValue("m", new BigDecimal(r.get("mid").asText()))
                    .addValue("s", new BigDecimal(r.get("sell").asText())).addValue("by", maker).addValue("ok", checker.id()));
        }
        audit.record("fx.rates", "exchange_rates", effective.toString(), Map.of("count", p.get("rates").size()));
        return effective.toString();
    }

    // ---- exchange ------------------------------------------------------------------------------------------------

    public record ExchangeIn(UUID fromAccountId, UUID toAccountId, String toAccountNumber, BigDecimal amount, String narrative) {}

    private record Quote(String from, String to, BigDecimal amount, BigDecimal credited, BigDecimal rate, BigDecimal baseAtMid,
                         BigDecimal creditedAtMid, BigDecimal income) {}

    /** What {@code amount} of the from-account's currency buys in the to-account's currency, and the bank's margin. */
    private Quote quote(String from, String to, BigDecimal amount, LocalDate day) {
        if (from.equals(to)) {
            throw ApiException.invalid("same_currency", "to_account_id");
        }
        Rates.Rate rf = rates.on(from, day);
        Rates.Rate rt = rates.on(to, day);
        // RWF the customer is given for what they hand over (the bank buys), then what that RWF buys (the bank sells).
        BigDecimal rwf = rates.foreign(from) ? amount.multiply(rf.buy()) : amount;
        BigDecimal credited = (rates.foreign(to) ? rwf.divide(rt.sell(), 2, RoundingMode.DOWN) : rwf.setScale(2, RoundingMode.DOWN));
        if (credited.signum() <= 0) {
            throw ApiException.invalid("amount_too_small", "amount");
        }
        BigDecimal baseAtMid = rates.toBase(from, amount, day);
        BigDecimal creditedAtMid = rates.toBase(to, credited, day);
        BigDecimal rate = credited.divide(amount, 6, RoundingMode.HALF_UP);
        return new Quote(from, to, amount, credited, rate, baseAtMid, creditedAtMid, baseAtMid.subtract(creditedAtMid));
    }

    public Map<String, Object> quote(UUID fromAccount, UUID toAccount, BigDecimal amount) {
        Quote q = quote(currency(fromAccount), currency(toAccount), Money.positive(amount, "amount"), rates.today());
        return Map.of("from_currency", q.from(), "to_currency", q.to(), "amount", q.amount(), "credited", q.credited(), "rate", q.rate());
    }

    @Transactional
    public Map<String, Object> exchange(ExchangeIn in, StaffPrincipal maker) {
        UUID to = in.toAccountId() != null ? in.toAccountId() : byNumber(in.toAccountNumber());
        if (in.fromAccountId() == null) {
            throw ApiException.invalid("required", "from_account_id");
        }
        BigDecimal amount = Money.positive(in.amount(), "amount");
        String narrative = in.narrative() == null || in.narrative().isBlank() ? "Currency exchange" : in.narrative().trim();
        Quote q = quote(currency(in.fromAccountId()), currency(to), amount, rates.today());
        BigDecimal limit = jdbc.queryForObject("SELECT transfer_authorise_above FROM bank_limits", Map.of(), BigDecimal.class);
        Map<String, Object> out = new LinkedHashMap<>();
        if (q.baseAtMid().compareTo(limit) > 0) {
            if (ledger.available(in.fromAccountId()).compareTo(amount) < 0) {
                throw ApiException.conflict("insufficient_funds");
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("from", in.fromAccountId().toString());
            p.put("to", to.toString());
            p.put("amount", amount.toPlainString());
            p.put("narrative", narrative);
            out.put("approval_id", approvals.create(EXCHANGE_KIND, "Exchange " + Money.text(amount) + " " + q.from() + " to " + q.to()
                    + " (about " + Money.text(q.credited()) + " " + q.to() + "): " + narrative, p, maker));
            return out;
        }
        LedgerService.Entry e = book(in.fromAccountId(), to, amount, narrative, maker.id(), null);
        out.put("ref", e.ref());
        out.put("credited", q.credited());
        out.put("rate", q.rate());
        return out;
    }

    @Transactional
    public String approveExchange(JsonNode p, UUID maker, StaffPrincipal checker) {
        return book(UUID.fromString(p.get("from").asText()), UUID.fromString(p.get("to").asText()), new BigDecimal(p.get("amount").asText()),
                p.get("narrative").asText(), maker, checker.id()).ref();
    }

    private LedgerService.Entry book(UUID from, UUID to, BigDecimal amount, String narrative, UUID maker, UUID checker) {
        LocalDate today = rates.today();
        Quote q = quote(currency(from), currency(to), amount, today);
        UUID income = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '4200'", Map.of(), UUID.class);
        String n = narrative + " · " + Money.text(amount) + " " + q.from() + " at " + q.rate().toPlainString() + " = " + Money.text(q.credited()) + " " + q.to();
        List<Leg> legs = List.of(Leg.debit(from, amount, n), Leg.credit(to, q.credited(), n));
        List<GlLeg> gls = new ArrayList<>();
        // Both currencies go through their positions at mid (the ledger adds those lines); the RWF side is balanced here.
        // RWF in: what the customer pays in RWF, or the from-currency's position equivalent (debited at mid).
        // RWF out: what the customer receives in RWF, or the to-currency's position equivalent (credited at mid).
        BigDecimal rwfIn = rates.foreign(q.from()) ? q.baseAtMid() : amount;
        BigDecimal rwfOut = rates.foreign(q.to()) ? q.creditedAtMid() : q.credited();
        BigDecimal margin = rwfIn.subtract(rwfOut);
        if (margin.signum() > 0) {
            gls.add(new GlLeg(income, null, margin, "Exchange margin · " + n));
        } else if (margin.signum() < 0) {
            gls.add(new GlLeg(income, margin.negate(), null, "Exchange margin · " + n));
        }
        UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = :id", Map.of("id", from), UUID.class);
        LedgerService.Entry e = ledger.book(new Booking(n.length() > 300 ? n.substring(0, 300) : n, "FXC", "FX", null, branch, maker, checker, null,
                legs, gls, true, null));
        audit.record("fx.exchange", "account", from, Map.of("ref", e.ref(), "amount", Money.text(amount), "currency", q.from()));
        return e;
    }

    // ---- revaluation ---------------------------------------------------------------------------------------------

    /** Each currency's position valued at the day's mid rate; the change since the last valuation is a gain or loss. */
    int revalue(LocalDate closing) {
        UUID income = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '4300'", Map.of(), UUID.class);
        UUID hq = jdbc.queryForObject("SELECT id FROM branches ORDER BY created_at, code LIMIT 1", Map.of(), UUID.class);
        int n = 0;
        for (String c : jdbc.queryForList("SELECT code FROM currencies WHERE code <> :b ORDER BY code", Map.of("b", rates.base()), String.class)) {
            String ccy = c.trim();
            BigDecimal position = balance("1950-" + ccy);      // debit-positive, in the currency
            BigDecimal equivalent = balance("1951-" + ccy);    // debit-positive, in RWF
            if (position.signum() == 0 && equivalent.signum() == 0) {
                continue;
            }
            BigDecimal valued = rates.toBase(ccy, position.negate(), closing);   // a credit position is currency the bank holds
            BigDecimal gain = valued.subtract(equivalent);
            if (gain.signum() == 0) {
                continue;
            }
            String text = "Revaluation of the " + ccy + " position at " + rates.on(ccy, closing).mid().stripTrailingZeros().toPlainString();
            List<GlLeg> gls = gain.signum() > 0
                    ? List.of(new GlLeg(rates.equivalent(ccy), gain, null, text), new GlLeg(income, null, gain, text))
                    : List.of(new GlLeg(income, gain.negate(), null, text), new GlLeg(rates.equivalent(ccy), null, gain.negate(), text));
            ledger.book(new Booking(text, "FXC", "FX", null, hq, AccountLedger.SYSTEM, null, null, List.of(), gls, false, closing));
            n++;
        }
        return n;
    }

    private BigDecimal balance(String gl) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = :c
                """, Map.of("c", gl), BigDecimal.class);
    }

    private String currency(UUID account) {
        if (account == null) {
            throw ApiException.invalid("required", "account_id");
        }
        return jdbc.query("SELECT currency FROM accounts WHERE id = :id", Map.of("id", account), (rs, i) -> rs.getString(1).trim()).stream()
                .findFirst().orElseThrow(ApiException::notFound);
    }

    private UUID byNumber(String number) {
        String n = number == null ? "" : number.replaceAll("\\D", "");
        return jdbc.query("SELECT id FROM accounts WHERE number = :n", Map.of("n", n), (rs, i) -> rs.getObject(1, UUID.class)).stream()
                .findFirst().orElseThrow(() -> ApiException.invalid("unknown_account_number", "to_account_number"));
    }
}
