package rw.corebanking.teller;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.account.AccountService;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.product.ProductService;
import rw.corebanking.security.StaffPrincipal;

/**
 * Cash. A branch's vault receives cash from (and sends it to) the bank's account at the National Bank, on the head
 * teller's request and the branch manager's approval. A teller's till opens with cash from the vault (the head teller
 * approves), takes customers' deposits and pays withdrawals, and closes with the cash counted: a shortage or an
 * overage is posted, and the cash goes back to the vault (the head teller approves). Cash above the bank's limit
 * waits for the head teller. Every movement is a journal entry: GL 1010 (vaults), 1020 (tills), 1100 (National Bank),
 * 5400 (shortages), 4900 (other income, for overages).
 */
@Service
public class TellerService {

    public static final String VAULT_KIND = "VAULT_CASH";
    public static final String TILL_OPEN_KIND = "TILL_OPEN";
    public static final String TILL_CLOSE_KIND = "TILL_CLOSE";
    public static final String CASH_KIND = "CASH_ABOVE_LIMIT";

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final AccountService accounts;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;
    private final rw.corebanking.fx.Rates rates;

    public TellerService(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, AccountService accounts, ApprovalService approvals,
                         BusinessDateService days, AuditService audit, rw.corebanking.fx.Rates rates) {
        this.rates = rates;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.accounts = accounts;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    private UUID gl(String code) {
        return jdbc.query("SELECT id FROM gl_accounts WHERE code = :c AND postable AND active", Map.of("c", code),
                (rs, i) -> rs.getObject(1, UUID.class)).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "gl_missing", code));
    }

    private UUID branchOf(StaffPrincipal s) {
        if (s.branchId() == null) {
            throw ApiException.conflict("staff_has_no_branch");
        }
        return s.branchId();
    }

    private void record(UUID branch, UUID till, long journal, String kind, BigDecimal amount) {
        record(branch, till, journal, kind, amount, "RWF");
    }

    private void record(UUID branch, UUID till, long journal, String kind, BigDecimal amount, String currency) {
        jdbc.update("""
                INSERT INTO cash_movements (branch_id, till_id, journal_id, kind, amount, currency) VALUES (:b, :t, :j, :k, :a, :c)
                """, new MapSqlParameterSource().addValue("b", branch).addValue("t", till).addValue("j", journal).addValue("k", kind).addValue("a", amount)
                .addValue("c", currency));
    }

    // Foreign-currency cash of a vault (holder = branch) or a till (holder = till), kept apart from the RWF balances.

    private BigDecimal foreignForUpdate(String holder, UUID id, String currency) {
        jdbc.update("INSERT INTO foreign_cash (holder, holder_id, currency) VALUES (:h, :i, :c) ON CONFLICT DO NOTHING",
                Map.of("h", holder, "i", id, "c", currency));
        return jdbc.queryForObject("SELECT balance FROM foreign_cash WHERE holder = :h AND holder_id = :i AND currency = :c FOR UPDATE",
                Map.of("h", holder, "i", id, "c", currency), BigDecimal.class);
    }

    private void addForeign(String holder, UUID id, String currency, BigDecimal delta) {
        foreignForUpdate(holder, id, currency);
        jdbc.update("UPDATE foreign_cash SET balance = balance + :d WHERE holder = :h AND holder_id = :i AND currency = :c",
                Map.of("d", delta, "h", holder, "i", id, "c", currency));
    }

    private String currency(String c) {
        String code = c == null || c.isBlank() ? "RWF" : c.trim().toUpperCase(java.util.Locale.ROOT);
        Integer known = jdbc.queryForObject("SELECT count(*) FROM currencies WHERE code = :c AND active", Map.of("c", code), Integer.class);
        if (known == null || known == 0) {
            throw ApiException.invalid("unknown_currency", "currency");
        }
        return code;
    }

    /** Foreign amounts given as {currency: amount}; zero or missing amounts dropped. */
    private Map<String, BigDecimal> foreignAmounts(Map<String, BigDecimal> in, String field, boolean zeroAllowed) {
        Map<String, BigDecimal> out = new java.util.TreeMap<>();
        if (in == null) {
            return out;
        }
        for (Map.Entry<String, BigDecimal> e : in.entrySet()) {
            String c = currency(e.getKey());
            if (!rates.foreign(c) || e.getValue() == null) {
                continue;
            }
            if (e.getValue().signum() == 0) {
                if (zeroAllowed) {
                    out.put(c, BigDecimal.ZERO.setScale(2));
                }
                continue;
            }
            out.put(c, Money.positive(e.getValue(), field + "." + c));
        }
        return out;
    }

    private static Map<String, String> plain(Map<String, BigDecimal> m) {
        Map<String, String> out = new java.util.TreeMap<>();
        m.forEach((k, v) -> out.put(k, v.toPlainString()));
        return out;
    }

    private static String describe(Map<String, BigDecimal> m) {
        StringBuilder b = new StringBuilder();
        m.forEach((k, v) -> b.append(", ").append(Money.text(v)).append(' ').append(k));
        return b.toString();
    }

    private BigDecimal vaultForUpdate(UUID branch) {
        jdbc.update("INSERT INTO vaults (branch_id) VALUES (:b) ON CONFLICT DO NOTHING", Map.of("b", branch));
        return jdbc.queryForObject("SELECT balance FROM vaults WHERE branch_id = :b FOR UPDATE", Map.of("b", branch), BigDecimal.class);
    }

    private LedgerService.Entry glOnly(String narrative, UUID branch, UUID maker, UUID checker, List<GlLeg> legs) {
        return ledger.book(new Booking(narrative, "TIL", "CASH", null, branch, maker, checker, null, List.of(), legs, false, null));
    }

    // ---- vault ---------------------------------------------------------------------------------------------------

    /** Cash into the vault from the National Bank (IN), or out to it (OUT). Branch manager approves. */
    @Transactional
    public UUID requestVault(String direction, BigDecimal amount, StaffPrincipal by) {
        return requestVault(direction, amount, "RWF", by);
    }

    /** RWF comes from (or goes to) the National Bank; foreign cash from (or to) the bank's nostro account in that currency. */
    @Transactional
    public UUID requestVault(String direction, BigDecimal amount, String currencyCode, StaffPrincipal by) {
        UUID branch = branchOf(by);
        BigDecimal a = Money.positive(amount, "amount");
        String c = currency(currencyCode);
        if (!"IN".equals(direction) && !"OUT".equals(direction)) {
            throw ApiException.invalid("invalid", "direction");
        }
        String other = rates.foreign(c) ? "the " + c + " nostro account" : "the National Bank";
        return approvals.create(VAULT_KIND, ("IN".equals(direction) ? "Cash into the vault from " + other + ": " : "Cash from the vault to " + other + ": ")
                + Money.text(a) + " " + c, Map.of("branch_id", branch.toString(), "direction", direction, "amount", a.toPlainString(), "currency", c), by);
    }

    @Transactional
    public String applyVault(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID branch = UUID.fromString(p.get("branch_id").asText());
        BigDecimal a = new BigDecimal(p.get("amount").asText());
        boolean in = "IN".equals(p.get("direction").asText());
        String c = p.has("currency") ? p.get("currency").asText() : "RWF";
        if (rates.foreign(c)) {
            if (!in && foreignForUpdate("VAULT", branch, c).compareTo(a) < 0) {
                throw ApiException.conflict("not_enough_cash_in_vault");
            }
            LedgerService.Entry e = glOnly(in ? c + " cash from the nostro account" : c + " cash to the nostro account", branch, maker, checker.id(),
                    List.of(new GlLeg(gl("1010-" + c), in ? a : null, in ? null : a, null), new GlLeg(gl("1210-" + c), in ? null : a, in ? a : null, null)));
            addForeign("VAULT", branch, c, in ? a : a.negate());
            record(branch, null, e.id(), in ? "VAULT_IN" : "VAULT_OUT", a, c);
            return e.ref();
        }
        BigDecimal vault = vaultForUpdate(branch);
        if (!in && vault.compareTo(a) < 0) {
            throw ApiException.conflict("not_enough_cash_in_vault");
        }
        LedgerService.Entry e = glOnly(in ? "Cash received from the National Bank" : "Cash sent to the National Bank", branch, maker, checker.id(),
                List.of(new GlLeg(gl("1010"), in ? a : null, in ? null : a, null), new GlLeg(gl("1100"), in ? null : a, in ? a : null, null)));
        jdbc.update("UPDATE vaults SET balance = balance + :d WHERE branch_id = :b", Map.of("d", in ? a : a.negate(), "b", branch));
        record(branch, null, e.id(), in ? "VAULT_IN" : "VAULT_OUT", a);
        return e.ref();
    }

    // ---- tills ---------------------------------------------------------------------------------------------------

    /** A teller asks to open their till with cash from the vault; the head teller approves and the cash moves. */
    @Transactional
    public UUID requestOpen(BigDecimal amount, StaffPrincipal teller) {
        return requestOpen(amount, Map.of(), teller);
    }

    @Transactional
    public UUID requestOpen(BigDecimal amount, Map<String, BigDecimal> foreignIn, StaffPrincipal teller) {
        UUID branch = branchOf(teller);
        BigDecimal a = amount == null || amount.signum() == 0 ? BigDecimal.ZERO : Money.positive(amount, "amount");
        Map<String, BigDecimal> foreign = foreignAmounts(foreignIn, "foreign", false);
        Integer open = jdbc.queryForObject("SELECT count(*) FROM tills WHERE teller_id = :t AND status <> 'CLOSED'", Map.of("t", teller.id()), Integer.class);
        if (open != null && open > 0) {
            throw ApiException.conflict("till_already_open");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tills (id, branch_id, teller_id, status) VALUES (:id, :b, :t, 'OPENING')",
                new MapSqlParameterSource().addValue("id", id).addValue("b", branch).addValue("t", teller.id()));
        return approvals.create(TILL_OPEN_KIND, "Open the till of " + teller.fullName() + " with " + Money.text(a) + " RWF" + describe(foreign)
                + " from the vault", Map.of("till_id", id.toString(), "amount", a.toPlainString(), "foreign", plain(foreign)), teller);
    }

    @Transactional
    public String applyOpen(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID till = UUID.fromString(p.get("till_id").asText());
        BigDecimal a = new BigDecimal(p.get("amount").asText());
        Map<String, Object> t = jdbc.queryForMap("SELECT branch_id, status FROM tills WHERE id = :id FOR UPDATE", Map.of("id", till));
        if (!"OPENING".equals(t.get("status"))) {
            throw ApiException.conflict("till_not_opening");
        }
        UUID branch = (UUID) t.get("branch_id");
        if (a.signum() > 0) {
            if (vaultForUpdate(branch).compareTo(a) < 0) {
                throw ApiException.conflict("not_enough_cash_in_vault");
            }
            LedgerService.Entry e = glOnly("Cash from the vault to a till", branch, maker, checker.id(),
                    List.of(new GlLeg(gl("1020"), a, null, null), new GlLeg(gl("1010"), null, a, null)));
            jdbc.update("UPDATE vaults SET balance = balance - :a WHERE branch_id = :b", Map.of("a", a, "b", branch));
            record(branch, till, e.id(), "TILL_OPEN", a);
        }
        if (p.has("foreign")) {
            var it = p.get("foreign").fields();
            while (it.hasNext()) {
                var f = it.next();
                String c = f.getKey();
                BigDecimal x = new BigDecimal(f.getValue().asText());
                if (foreignForUpdate("VAULT", branch, c).compareTo(x) < 0) {
                    throw ApiException.conflict("not_enough_cash_in_vault");
                }
                LedgerService.Entry e = glOnly(c + " cash from the vault to a till", branch, maker, checker.id(),
                        List.of(new GlLeg(gl("1020-" + c), x, null, null), new GlLeg(gl("1010-" + c), null, x, null)));
                addForeign("VAULT", branch, c, x.negate());
                addForeign("TILL", till, c, x);
                record(branch, till, e.id(), "TILL_OPEN", x, c);
            }
        }
        jdbc.update("UPDATE tills SET status = 'OPEN', balance = :a, opened_on = :d WHERE id = :id",
                new MapSqlParameterSource().addValue("a", a).addValue("d", days.current().date()).addValue("id", till));
        return till.toString();
    }

    public void openingRejected(JsonNode p) {
        jdbc.update("UPDATE tills SET status = 'CLOSED', closed_at = now() WHERE id = :id AND status = 'OPENING'",
                Map.of("id", UUID.fromString(p.get("till_id").asText())));
    }

    /** The teller counts the cash and asks to close; the head teller approves: difference posted, cash back to the vault. */
    @Transactional
    public UUID requestClose(BigDecimal counted, StaffPrincipal teller) {
        return requestClose(counted, Map.of(), teller);
    }

    /** Every currency the till holds must be counted (RWF in {@code counted}, the others in {@code foreignCounted}). */
    @Transactional
    public UUID requestClose(BigDecimal counted, Map<String, BigDecimal> foreignCounted, StaffPrincipal teller) {
        Map<String, Object> t = myTill(teller, true);
        BigDecimal c = counted == null ? null : counted.signum() == 0 ? BigDecimal.ZERO.setScale(2) : Money.positive(counted, "counted");
        if (c == null) {
            throw ApiException.invalid("required", "counted");
        }
        UUID till = (UUID) t.get("id");
        Map<String, BigDecimal> foreign = foreignAmounts(foreignCounted, "foreign_counted", true);
        StringBuilder text = new StringBuilder("Close the till of " + teller.fullName() + ": counted " + Money.text(c) + " RWF, expected "
                + Money.text((BigDecimal) t.get("balance")) + note(c.subtract((BigDecimal) t.get("balance"))));
        for (Map<String, Object> f : jdbc.queryForList("SELECT currency, balance FROM foreign_cash WHERE holder = 'TILL' AND holder_id = :t ORDER BY currency",
                Map.of("t", till))) {
            String cur = ((String) f.get("currency")).trim();
            BigDecimal bal = (BigDecimal) f.get("balance");
            BigDecimal cnt = foreign.get(cur);
            if (cnt == null) {
                if (bal.signum() == 0) {
                    cnt = BigDecimal.ZERO.setScale(2);
                } else {
                    throw ApiException.invalid("count_every_currency", "foreign_counted." + cur);
                }
            }
            jdbc.update("UPDATE foreign_cash SET counted = :n WHERE holder = 'TILL' AND holder_id = :t AND currency = :c",
                    Map.of("n", cnt, "t", till, "c", cur));
            text.append("; ").append(cur).append(" counted ").append(Money.text(cnt)).append(", expected ").append(Money.text(bal)).append(note(cnt.subtract(bal)));
        }
        jdbc.update("UPDATE tills SET status = 'CLOSING', counted = :c WHERE id = :id", Map.of("c", c, "id", till));
        String summary = text.length() > 300 ? text.substring(0, 297) + "..." : text.toString();
        return approvals.create(TILL_CLOSE_KIND, summary, Map.of("till_id", till.toString()), teller);
    }

    private static String note(BigDecimal diff) {
        return diff.signum() == 0 ? " (balanced)" : diff.signum() < 0 ? " · SHORT " + Money.text(diff.negate()) : " · OVER " + Money.text(diff);
    }

    @Transactional
    public String applyClose(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID till = UUID.fromString(p.get("till_id").asText());
        Map<String, Object> t = jdbc.queryForMap("SELECT * FROM tills WHERE id = :id FOR UPDATE", Map.of("id", till));
        if (!"CLOSING".equals(t.get("status"))) {
            throw ApiException.conflict("till_not_closing");
        }
        UUID branch = (UUID) t.get("branch_id");
        BigDecimal balance = (BigDecimal) t.get("balance");
        BigDecimal counted = (BigDecimal) t.get("counted");
        BigDecimal diff = counted.subtract(balance);
        if (diff.signum() < 0) {
            LedgerService.Entry e = glOnly("Till shortage", branch, maker, checker.id(),
                    List.of(new GlLeg(gl("5400"), diff.negate(), null, null), new GlLeg(gl("1020"), null, diff.negate(), null)));
            record(branch, till, e.id(), "SHORTAGE", diff.negate());
        } else if (diff.signum() > 0) {
            LedgerService.Entry e = glOnly("Till overage", branch, maker, checker.id(),
                    List.of(new GlLeg(gl("1020"), diff, null, null), new GlLeg(gl("4900"), null, diff, null)));
            record(branch, till, e.id(), "OVERAGE", diff);
        }
        if (counted.signum() > 0) {
            vaultForUpdate(branch);
            LedgerService.Entry e = glOnly("Cash from a till back to the vault", branch, maker, checker.id(),
                    List.of(new GlLeg(gl("1010"), counted, null, null), new GlLeg(gl("1020"), null, counted, null)));
            jdbc.update("UPDATE vaults SET balance = balance + :a WHERE branch_id = :b", Map.of("a", counted, "b", branch));
            record(branch, till, e.id(), "TILL_CLOSE", counted);
        }
        // Each foreign currency: difference to shortages or overages (in RWF at the mid rate), the count back to the vault.
        for (Map<String, Object> f : jdbc.queryForList("SELECT currency, balance, counted FROM foreign_cash WHERE holder = 'TILL' AND holder_id = :t FOR UPDATE",
                Map.of("t", till))) {
            String cur = ((String) f.get("currency")).trim();
            BigDecimal bal = (BigDecimal) f.get("balance");
            BigDecimal cnt = f.get("counted") == null ? bal : (BigDecimal) f.get("counted");
            BigDecimal d = cnt.subtract(bal);
            if (d.signum() < 0) {
                LedgerService.Entry e = glOnly("Till shortage (" + cur + ")", branch, maker, checker.id(),
                        List.of(new GlLeg(gl("5400"), rates.toBase(cur, d.negate(), null), null, null), new GlLeg(gl("1020-" + cur), null, d.negate(), null)));
                record(branch, till, e.id(), "SHORTAGE", d.negate(), cur);
            } else if (d.signum() > 0) {
                LedgerService.Entry e = glOnly("Till overage (" + cur + ")", branch, maker, checker.id(),
                        List.of(new GlLeg(gl("1020-" + cur), d, null, null), new GlLeg(gl("4900"), null, rates.toBase(cur, d, null), null)));
                record(branch, till, e.id(), "OVERAGE", d, cur);
            }
            if (cnt.signum() > 0) {
                LedgerService.Entry e = glOnly(cur + " cash from a till back to the vault", branch, maker, checker.id(),
                        List.of(new GlLeg(gl("1010-" + cur), cnt, null, null), new GlLeg(gl("1020-" + cur), null, cnt, null)));
                addForeign("VAULT", branch, cur, cnt);
                record(branch, till, e.id(), "TILL_CLOSE", cnt, cur);
            }
            jdbc.update("UPDATE foreign_cash SET balance = 0, counted = NULL WHERE holder = 'TILL' AND holder_id = :t AND currency = :c",
                    Map.of("t", till, "c", cur));
        }
        jdbc.update("UPDATE tills SET status = 'CLOSED', balance = 0, closed_at = now() WHERE id = :id", Map.of("id", till));
        audit.record("till.closed", "till", till, Map.of("counted", counted.toPlainString(), "difference", diff.toPlainString()));
        return till.toString();
    }

    public void closingRejected(JsonNode p) {
        jdbc.update("UPDATE tills SET status = 'OPEN', counted = NULL WHERE id = :id AND status = 'CLOSING'",
                Map.of("id", UUID.fromString(p.get("till_id").asText())));
        jdbc.update("UPDATE foreign_cash SET counted = NULL WHERE holder = 'TILL' AND holder_id = :id", Map.of("id", UUID.fromString(p.get("till_id").asText())));
    }

    // ---- customers' cash ----------------------------------------------------------------------------------------

    public record CashIn(String accountNumber, BigDecimal amount, String narrative) {}

    /** A deposit (in) or withdrawal (out) at the teller's open till. Above the bank's cash limit, the head teller approves. */
    @Transactional
    public Map<String, Object> cash(boolean deposit, CashIn in, StaffPrincipal teller) {
        Map<String, Object> t = myTill(teller, true);
        BigDecimal a = Money.positive(in.amount(), "amount");
        UUID account = accountId(in.accountNumber());
        String cur = accountCurrency(account);
        BigDecimal limit = jdbc.queryForObject("SELECT cash_authorise_above FROM bank_limits", Map.of(), BigDecimal.class);
        String narrative = in.narrative() == null || in.narrative().isBlank() ? (deposit ? "Cash deposit" : "Cash withdrawal") : in.narrative().trim();
        Map<String, Object> out = new LinkedHashMap<>();
        if (rates.toBase(cur, a, null).compareTo(limit) > 0) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("till_id", t.get("id").toString());
            payload.put("account_id", account.toString());
            payload.put("deposit", deposit);
            payload.put("amount", a.toPlainString());
            payload.put("narrative", narrative);
            out.put("approval_id", approvals.create(CASH_KIND, (deposit ? "Cash deposit of " : "Cash withdrawal of ") + Money.text(a) + " " + cur + ", account "
                    + in.accountNumber() + " (above the cash limit)", payload, teller));
            return out;
        }
        out.put("ref", bookCash((UUID) t.get("id"), account, deposit, a, narrative, teller.id(), null).ref());
        return out;
    }

    @Transactional
    public String applyCash(JsonNode p, UUID maker, StaffPrincipal checker) {
        return bookCash(UUID.fromString(p.get("till_id").asText()), UUID.fromString(p.get("account_id").asText()), p.get("deposit").asBoolean(),
                new BigDecimal(p.get("amount").asText()), p.get("narrative").asText(), maker, checker.id()).ref();
    }

    private LedgerService.Entry bookCash(UUID till, UUID account, boolean deposit, BigDecimal a, String narrative, UUID maker, UUID checker) {
        Map<String, Object> t = jdbc.queryForMap("SELECT branch_id, status, balance FROM tills WHERE id = :id FOR UPDATE", Map.of("id", till));
        if (!"OPEN".equals(t.get("status"))) {
            throw ApiException.conflict("till_not_open");
        }
        String cur = accountCurrency(account);
        boolean foreign = rates.foreign(cur);
        BigDecimal inTill = foreign ? foreignForUpdate("TILL", till, cur) : (BigDecimal) t.get("balance");
        if (!deposit && inTill.compareTo(a) < 0) {
            throw ApiException.conflict("not_enough_cash_in_till");
        }
        UUID branch = (UUID) t.get("branch_id");
        String tillGl = foreign ? "1020-" + cur : "1020";
        List<Leg> legs = new ArrayList<>();
        List<GlLeg> gl = new ArrayList<>();
        if (deposit) {
            legs.add(Leg.credit(account, a, narrative));
            gl.add(new GlLeg(gl(tillGl), a, null, "Cash in"));
        } else {
            legs.add(Leg.debit(account, a, narrative));
            gl.add(new GlLeg(gl(tillGl), null, a, "Cash out"));
            for (Map<String, Object> c : accounts.charges(account, "WITHDRAWAL")) {
                BigDecimal fee = ProductService.feeIn(rates, cur, c, a, null);
                if (fee.signum() > 0) {
                    legs.add(Leg.debit(account, fee, c.get("name") + " (" + c.get("code") + ")"));
                    gl.add(new GlLeg((UUID) c.get("income_gl_id"), null, rates.toBase(cur, fee, null), (String) c.get("name")));
                }
            }
        }
        LedgerService.Entry e = ledger.book(new Booking(narrative, deposit ? "DEP" : "WDL", "CASH", null, branch, maker, checker, null, legs, gl, true, null));
        if (foreign) {
            addForeign("TILL", till, cur, deposit ? a : a.negate());
        } else {
            jdbc.update("UPDATE tills SET balance = balance + :d WHERE id = :id", Map.of("d", deposit ? a : a.negate(), "id", till));
        }
        record(branch, till, e.id(), deposit ? "DEPOSIT" : "WITHDRAWAL", a, cur);
        return e;
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    private Map<String, Object> myTill(StaffPrincipal teller, boolean mustBeOpen) {
        List<Map<String, Object>> t = jdbc.queryForList("SELECT * FROM tills WHERE teller_id = :t AND status <> 'CLOSED'", Map.of("t", teller.id()));
        if (t.isEmpty() || (mustBeOpen && !"OPEN".equals(t.get(0).get("status")))) {
            throw ApiException.conflict("till_not_open");
        }
        return t.get(0);
    }

    private UUID accountId(String number) {
        String n = number == null ? "" : number.replaceAll("\\D", "");
        List<Map<String, Object>> found = jdbc.queryForList("SELECT id, currency FROM accounts WHERE number = :n", Map.of("n", n));
        if (found.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown_account_number", "account_number");
        }
        return (UUID) found.get(0).get("id");
    }

    private String accountCurrency(UUID account) {
        return jdbc.queryForObject("SELECT currency FROM accounts WHERE id = :id", Map.of("id", account), String.class).trim();
    }

    /** The teller's till (if any), today's cash movements on it, and the branch's vault. */
    public Map<String, Object> desk(StaffPrincipal s) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> t = jdbc.queryForList("""
                SELECT id::text AS id, status, balance::text AS balance, opened_on, counted::text AS counted FROM tills
                WHERE teller_id = :t AND status <> 'CLOSED'
                """, Map.of("t", s.id()));
        out.put("till", t.isEmpty() ? null : t.get(0));
        out.put("movements", t.isEmpty() ? List.of() : jdbc.queryForList("""
                SELECT m.kind, m.amount::text AS amount, m.currency, m.created_at, j.ref, j.narrative FROM cash_movements m JOIN journal_entries j ON j.id = m.journal_id
                WHERE m.till_id = CAST(:t AS uuid) ORDER BY m.id DESC LIMIT 100
                """, Map.of("t", t.get(0).get("id"))));
        out.put("vault", s.branchId() == null ? null : jdbc.query("SELECT balance::text FROM vaults WHERE branch_id = :b", Map.of("b", s.branchId()),
                (rs, i) -> rs.getString(1)).stream().findFirst().orElse("0.00"));
        out.put("till_foreign", t.isEmpty() ? List.of() : jdbc.queryForList("""
                SELECT currency, balance::text AS balance FROM foreign_cash WHERE holder = 'TILL' AND holder_id = CAST(:t AS uuid) AND balance > 0 ORDER BY currency
                """, Map.of("t", t.get(0).get("id"))));
        out.put("vault_foreign", s.branchId() == null ? List.of() : jdbc.queryForList("""
                SELECT currency, balance::text AS balance FROM foreign_cash WHERE holder = 'VAULT' AND holder_id = :b AND balance > 0 ORDER BY currency
                """, Map.of("b", s.branchId())));
        out.put("tills", s.branchId() == null ? List.of() : jdbc.queryForList("""
                SELECT t.id::text AS id, t.status, t.balance::text AS balance, t.opened_on, s.full_name AS teller FROM tills t JOIN staff s ON s.id = t.teller_id
                WHERE t.branch_id = :b AND t.status <> 'CLOSED' ORDER BY s.full_name
                """, Map.of("b", s.branchId())));
        return out;
    }
}
