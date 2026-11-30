package rw.corebanking.account;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.common.ApiException;
import rw.corebanking.ledger.LedgerService;

/**
 * Every movement of a customer's money goes through here: one balanced journal entry (each account leg posted to its
 * product's GL), the accounts' balances, and one account entry per leg with the balance after it, in one
 * transaction. Accounts are locked in a fixed order, so two bookings never wait on each other in a circle.
 */
@Service
public class AccountLedger {

    /** The maker of close-of-business postings (a staff row that cannot sign in). */
    public static final UUID SYSTEM = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final NamedParameterJdbcTemplate jdbc;
    private final LedgerService ledger;
    private final rw.corebanking.fx.Rates rates;

    public AccountLedger(NamedParameterJdbcTemplate jdbc, LedgerService ledger, rw.corebanking.fx.Rates rates) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.rates = rates;
    }

    public record Leg(UUID account, BigDecimal debit, BigDecimal credit, String narrative) {
        public static Leg debit(UUID account, BigDecimal amount, String narrative) {
            return new Leg(account, amount, null, narrative);
        }

        public static Leg credit(UUID account, BigDecimal amount, String narrative) {
            return new Leg(account, null, amount, narrative);
        }
    }

    public record GlLeg(UUID gl, BigDecimal debit, BigDecimal credit, String narrative) {}

    /**
     * @param customer  the customer's own instruction: restrictions, dormancy, holds and the minimum balance apply, and
     *                  it counts as activity (dormancy). Otherwise (interest, charges, reversals) only "never below zero".
     * @param closing   set by close-of-business jobs: booked on the day being closed
     */
    public record Booking(String narrative, String code, String source, LocalDate valueDate, UUID branchId, UUID maker,
                          UUID checker, Long reversalOf, List<Leg> accounts, List<GlLeg> gl, boolean customer, LocalDate closing) {}

    private record Acct(UUID id, String number, String status, String restriction, BigDecimal balance, BigDecimal held,
                        BigDecimal minBalance, UUID gl, BigDecimal overdraft, String currency) {}

    @Transactional
    public LedgerService.Entry book(Booking b) {
        List<UUID> ids = b.accounts().stream().map(Leg::account).distinct().sorted().toList();
        Map<UUID, Acct> accounts = new HashMap<>();
        for (UUID id : ids) {
            List<Acct> found = jdbc.query("""
                    SELECT a.id, a.number, a.status, a.restriction, a.balance, p.min_balance, p.balance_gl_id, a.overdraft_limit, a.currency,
                           (SELECT coalesce(sum(h.amount), 0) FROM holds h WHERE h.account_id = a.id AND h.status = 'ACTIVE') AS held
                    FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id FOR UPDATE OF a
                    """, Map.of("id", id), (rs, i) -> new Acct(rs.getObject("id", UUID.class), rs.getString("number"),
                    rs.getString("status"), rs.getString("restriction"), rs.getBigDecimal("balance"), rs.getBigDecimal("held"),
                    rs.getBigDecimal("min_balance"), rs.getObject("balance_gl_id", UUID.class), rs.getBigDecimal("overdraft_limit"),
                    rs.getString("currency").trim()));
            if (found.isEmpty()) {
                throw ApiException.notFound();
            }
            accounts.put(id, found.get(0));
        }
        Map<UUID, BigDecimal> net = new HashMap<>();
        for (Leg l : b.accounts()) {
            net.merge(l.account(), zero(l.credit()).subtract(zero(l.debit())), BigDecimal::add);
        }
        for (Acct a : accounts.values()) {
            boolean debits = b.accounts().stream().anyMatch(l -> l.account().equals(a.id()) && zero(l.debit()).signum() > 0);
            boolean credits = b.accounts().stream().anyMatch(l -> l.account().equals(a.id()) && zero(l.credit()).signum() > 0);
            if (!a.status().equals("ACTIVE") && !a.status().equals("DORMANT")) {
                throw new ApiException(HttpStatus.CONFLICT, "account_not_active", a.number());
            }
            if (b.customer()) {
                if (a.status().equals("DORMANT") && debits) {
                    throw new ApiException(HttpStatus.CONFLICT, "account_dormant", a.number());
                }
                if (debits && (a.restriction().equals("NO_DEBITS") || a.restriction().equals("ALL"))
                        || credits && (a.restriction().equals("NO_CREDITS") || a.restriction().equals("ALL"))) {
                    throw new ApiException(HttpStatus.CONFLICT, "account_restricted", a.number());
                }
            }
            BigDecimal after = a.balance().add(net.get(a.id()));
            // An overdraft lowers the floor. Debit interest on an overdrawn account is charged even past the limit.
            BigDecimal floor = b.customer() ? a.held().add(a.minBalance()).subtract(a.overdraft()) : a.overdraft().negate();
            boolean debitInterest = !b.customer() && "ODI".equals(b.code());
            if (!debitInterest && net.get(a.id()).signum() < 0 && after.compareTo(floor) < 0) {
                throw new ApiException(HttpStatus.CONFLICT, "insufficient_funds", a.number());
            }
        }

        List<LedgerService.Line> lines = new ArrayList<>();
        for (Leg l : b.accounts()) {
            lines.add(new LedgerService.Line(accounts.get(l.account()).gl(), l.debit(), l.credit(), cut(l.narrative() == null ? b.narrative() : l.narrative())));
        }
        for (GlLeg g : b.gl()) {
            lines.add(new LedgerService.Line(g.gl(), g.debit(), g.credit(), cut(g.narrative() == null ? b.narrative() : g.narrative())));
        }
        lines.addAll(positions(b, accounts));
        LedgerService.Posting posting = new LedgerService.Posting(cut(b.narrative()), b.source(), b.valueDate(), b.branchId(), b.maker(),
                b.checker(), b.reversalOf(), lines);
        LedgerService.Entry e = b.closing() != null ? ledger.postDuringClose(posting, b.closing()) : ledger.post(posting);

        Map<UUID, BigDecimal> running = new HashMap<>();
        accounts.values().forEach(a -> running.put(a.id(), a.balance()));
        for (Leg l : b.accounts()) {
            BigDecimal after = running.get(l.account()).add(zero(l.credit())).subtract(zero(l.debit()));
            running.put(l.account(), after);
            jdbc.update("""
                    INSERT INTO account_entries (account_id, journal_id, business_date, value_date, code, narrative, debit, credit, balance_after)
                    VALUES (:a, :j, :bd, :vd, :code, :n, :d, :c, :after)
                    """, new MapSqlParameterSource().addValue("a", l.account()).addValue("j", e.id()).addValue("bd", e.businessDate())
                    .addValue("vd", e.valueDate()).addValue("code", b.code()).addValue("n", cut(l.narrative() == null ? b.narrative() : l.narrative()))
                    .addValue("d", zero(l.debit())).addValue("c", zero(l.credit())).addValue("after", after));
        }
        for (Map.Entry<UUID, BigDecimal> r : running.entrySet()) {
            jdbc.update("""
                    UPDATE accounts SET balance = :b, last_activity_on = CASE WHEN :customer THEN CAST(:bd AS date) ELSE last_activity_on END
                    WHERE id = :id
                    """, new MapSqlParameterSource().addValue("b", r.getValue()).addValue("customer", b.customer())
                    .addValue("bd", e.businessDate()).addValue("id", r.getKey()));
        }
        return e;
    }

    /**
     * A booking may leave a foreign currency out of balance (a customer's USD account against an RWF income account,
     * say): each such currency is balanced through its position account, and the position's RWF equivalent at the mid
     * rate. The caller values the RWF side at the same rate ({@link rw.corebanking.fx.Rates#toBase}).
     */
    private List<LedgerService.Line> positions(Booking b, Map<UUID, Acct> accounts) {
        Map<String, BigDecimal> open = new HashMap<>();
        for (Leg l : b.accounts()) {
            open.merge(accounts.get(l.account()).currency(), zero(l.debit()).subtract(zero(l.credit())), BigDecimal::add);
        }
        if (!b.gl().isEmpty()) {
            Map<UUID, String> ccy = new HashMap<>();
            jdbc.query("SELECT id, currency FROM gl_accounts WHERE id IN (:ids)", Map.of("ids", b.gl().stream().map(GlLeg::gl).distinct().toList()),
                    rs -> { ccy.put(rs.getObject(1, UUID.class), rs.getString(2).trim()); });
            for (GlLeg g : b.gl()) {
                open.merge(ccy.get(g.gl()), zero(g.debit()).subtract(zero(g.credit())), BigDecimal::add);
            }
        }
        List<LedgerService.Line> out = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> e : open.entrySet()) {
            BigDecimal d = e.getValue();
            if (!rates.foreign(e.getKey()) || d.signum() == 0) {
                continue;
            }
            java.time.LocalDate day = b.closing() != null ? b.closing() : rates.today();
            BigDecimal base = rates.toBase(e.getKey(), d.abs(), day);
            String n = cut(b.narrative() + " (" + e.getKey() + " position)");
            if (d.signum() > 0) {
                out.add(new LedgerService.Line(rates.position(e.getKey()), null, d, n));
                out.add(new LedgerService.Line(rates.equivalent(e.getKey()), base, null, n));
            } else {
                out.add(new LedgerService.Line(rates.position(e.getKey()), d.negate(), null, n));
                out.add(new LedgerService.Line(rates.equivalent(e.getKey()), null, base, n));
            }
        }
        return out;
    }

    /** What the customer may use now: the balance less holds and the product's minimum balance, plus any overdraft. */
    public BigDecimal available(UUID account) {
        return jdbc.queryForObject("""
                SELECT a.balance + a.overdraft_limit - p.min_balance - (SELECT coalesce(sum(h.amount), 0) FROM holds h WHERE h.account_id = a.id AND h.status = 'ACTIVE')
                FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id
                """, Map.of("id", account), BigDecimal.class);
    }

    static BigDecimal zero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String cut(String s) {
        return s == null ? null : s.length() > 300 ? s.substring(0, 300) : s;
    }
}
