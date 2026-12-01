package rw.corebanking.account;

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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.product.ProductService;
import rw.corebanking.security.StaffPrincipal;

/**
 * Customers' accounts: opening (authorised by a branch manager, or by compliance for a high-risk customer), fixed
 * deposits (funded from the customer's account when approved), transfers (authorised above the bank's limit), holds,
 * posting restrictions, reactivation of dormant accounts, closure, reversals and statements.
 */
@Service
public class AccountService {

    public static final String OPEN_KIND = "ACCOUNT_OPENING";
    public static final String OPEN_HIGH_RISK_KIND = "ACCOUNT_OPENING_HIGH_RISK";
    public static final String TRANSFER_KIND = "TRANSFER";
    public static final String HOLD_RELEASE_KIND = "HOLD_RELEASE";
    public static final String RESTRICTION_KIND = "ACCOUNT_RESTRICTION";
    public static final String REACTIVATION_KIND = "ACCOUNT_REACTIVATION";
    public static final String CLOSURE_KIND = "ACCOUNT_CLOSURE";
    public static final String REVERSAL_KIND = "ACCOUNT_REVERSAL";

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final LedgerService journal;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;
    private final rw.corebanking.fx.Rates rates;
    private final rw.corebanking.tax.WithholdingTax tax;

    public AccountService(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, LedgerService journal, ApprovalService approvals,
                          BusinessDateService days, AuditService audit, rw.corebanking.fx.Rates rates, rw.corebanking.tax.WithholdingTax tax) {
        this.rates = rates;
        this.tax = tax;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.journal = journal;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    // ---- opening -------------------------------------------------------------------------------------------------

    public record OpenIn(UUID customerId, String productCode, String title, BigDecimal amount, UUID fundingAccountId,
                         String maturityInstruction, UUID payoutAccountId) {}

    @Transactional
    public Map<String, Object> open(OpenIn in, StaffPrincipal maker) {
        if (in.customerId() == null) {
            throw ApiException.invalid("required", "customer_id");
        }
        Map<String, Object> c = one("SELECT id, number, display_name, status, risk_rating, branch_id FROM customers WHERE id = :id", in.customerId());
        if (!"ACTIVE".equals(c.get("status"))) {
            throw ApiException.conflict("customer_not_active");
        }
        List<Map<String, Object>> found = jdbc.queryForList("SELECT * FROM products WHERE code = :c",
                Map.of("c", in.productCode() == null ? "" : in.productCode().trim().toUpperCase(Locale.ROOT)));
        if (found.isEmpty() || !"ACTIVE".equals(found.get(0).get("status"))) {
            throw ApiException.invalid("unknown_product", "product_code");
        }
        Map<String, Object> p = found.get(0);
        boolean deposit = "FIXED_DEPOSIT".equals(p.get("line"));
        String title = in.title() == null || in.title().isBlank() ? (String) c.get("display_name") : in.title().trim();
        if (title.length() > 200) {
            throw ApiException.invalid("invalid", "title");
        }
        BigDecimal amount = null;
        UUID funding = null;
        UUID payout = null;
        String instruction = null;
        if (deposit) {
            amount = Money.positive(in.amount(), "amount");
            if (amount.compareTo((BigDecimal) p.get("min_opening")) < 0) {
                throw ApiException.invalid("below_min_opening", "amount");
            }
            funding = ownAccount(in.fundingAccountId(), in.customerId(), "funding_account_id");
            payout = in.payoutAccountId() == null ? funding : ownAccount(in.payoutAccountId(), in.customerId(), "payout_account_id");
            for (UUID x : List.of(funding, payout)) {
                String ccy = jdbc.queryForObject("SELECT currency FROM accounts WHERE id = :id", Map.of("id", x), String.class).trim();
                if (!ccy.equals(((String) p.get("currency")).trim())) {
                    throw ApiException.invalid("deposit_currency_mismatch", x.equals(funding) ? "funding_account_id" : "payout_account_id");
                }
            }
            instruction = in.maturityInstruction() == null ? "PAY_OUT" : in.maturityInstruction().trim().toUpperCase(Locale.ROOT);
            if (!instruction.equals("PAY_OUT") && !instruction.equals("ROLL_OVER")) {
                throw ApiException.invalid("invalid", "maturity_instruction");
            }
            if (ledger.available(funding).compareTo(amount) < 0) {
                throw ApiException.conflict("insufficient_funds");
            }
        }
        UUID id = UUID.randomUUID();
        String number = number();
        jdbc.update("""
                INSERT INTO accounts (id, number, customer_id, product_id, branch_id, currency, title, status, principal,
                    maturity_instruction, payout_account_id, funding_account_id, created_by)
                VALUES (:id, :number, :customer, :product, :branch, :currency, :title, 'PENDING', :principal, :instruction, :payout, :funding, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("number", number).addValue("customer", in.customerId())
                .addValue("product", p.get("id")).addValue("branch", c.get("branch_id")).addValue("currency", p.get("currency"))
                .addValue("title", title).addValue("principal", amount).addValue("instruction", instruction).addValue("payout", payout)
                .addValue("funding", funding).addValue("by", maker.id()));
        boolean high = "HIGH".equals(c.get("risk_rating"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("account_id", id.toString());
        payload.put("number", number);
        payload.put("customer", c.get("display_name") + " (" + c.get("number") + ")");
        payload.put("product", p.get("code") + " " + p.get("name"));
        payload.put("amount", amount == null ? null : amount.toPlainString());
        String summary = "Open " + p.get("name") + " " + format(number) + " for " + c.get("display_name")
                + (amount == null ? "" : ", " + Money.text(amount) + " RWF") + (high ? " · high-risk customer" : "");
        UUID approval = approvals.create(high ? OPEN_HIGH_RISK_KIND : OPEN_KIND, cut(summary), payload, maker);
        audit.record("account.opened", "account", id, Map.of("number", number, "product", p.get("code")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("number", number);
        out.put("approval_id", approval);
        return out;
    }

    @Transactional
    public String approveOpening(JsonNode payload, StaffPrincipal checker) {
        UUID id = UUID.fromString(payload.get("account_id").asText());
        Map<String, Object> a = oneForUpdate(id);
        if (!"PENDING".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_pending");
        }
        Map<String, Object> p = one("SELECT * FROM products WHERE id = :id", (UUID) a.get("product_id"));
        LocalDate today = days.current().date();
        boolean deposit = "FIXED_DEPOSIT".equals(p.get("line"));
        jdbc.update("""
                UPDATE accounts SET status = 'ACTIVE', opened_on = :today, last_activity_on = :today, approved_by = :by,
                    interest_rate = :rate, maturity_date = :maturity WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("today", today).addValue("by", checker.id())
                .addValue("rate", deposit ? p.get("interest_rate") : null)
                .addValue("maturity", deposit ? today.plusDays(((Number) p.get("term_days")).longValue()) : null));
        if (deposit) {
            BigDecimal principal = (BigDecimal) a.get("principal");
            ledger.book(new Booking("Fixed deposit " + format((String) a.get("number")) + " placed", "FDO", "DEPOSIT", null,
                    (UUID) a.get("branch_id"), (UUID) a.get("created_by"), checker.id(), null,
                    List.of(Leg.debit((UUID) a.get("funding_account_id"), principal, null), Leg.credit(id, principal, null)),
                    List.of(), true, null));
        }
        audit.record("account.approved", "account", id, Map.of("number", a.get("number")));
        return (String) a.get("number");
    }

    @Transactional
    public void openingRejected(JsonNode payload) {
        jdbc.update("UPDATE accounts SET status = 'REJECTED' WHERE id = :id AND status = 'PENDING'",
                Map.of("id", UUID.fromString(payload.get("account_id").asText())));
    }

    // ---- transfers -----------------------------------------------------------------------------------------------

    public record TransferIn(UUID fromAccountId, UUID toAccountId, BigDecimal amount, String narrative, String toAccountNumber) {}

    /** Booked at once up to the bank's limit; above it, it waits for a branch manager. Transfer charges come with it. */
    @Transactional
    public Map<String, Object> transfer(TransferIn in, StaffPrincipal maker) {
        UUID to = in.toAccountId() != null ? in.toAccountId() : byNumber(in.toAccountNumber());
        BigDecimal amount = Money.positive(in.amount(), "amount");
        String narrative = in.narrative() == null || in.narrative().isBlank() ? "Transfer" : in.narrative().trim();
        checkTransfer(in.fromAccountId(), to);
        BigDecimal limit = jdbc.queryForObject("SELECT transfer_authorise_above FROM bank_limits", Map.of(), BigDecimal.class);
        Map<String, Object> out = new LinkedHashMap<>();
        if (amount.compareTo(limit) > 0) {
            if (ledger.available(in.fromAccountId()).compareTo(amount) < 0) {
                throw ApiException.conflict("insufficient_funds");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("from", in.fromAccountId().toString());
            payload.put("to", to.toString());
            payload.put("amount", amount.toPlainString());
            payload.put("narrative", narrative);
            payload.put("from_number", number(in.fromAccountId()));
            payload.put("to_number", number(to));
            out.put("approval_id", approvals.create(TRANSFER_KIND, cut("Transfer " + Money.text(amount) + " RWF from "
                    + format(number(in.fromAccountId())) + " to " + format(number(to)) + ": " + narrative), payload, maker));
            return out;
        }
        out.put("ref", bookTransfer(in.fromAccountId(), to, amount, narrative, maker.id(), null).ref());
        return out;
    }

    @Transactional
    public String approveTransfer(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID from = UUID.fromString(p.get("from").asText());
        UUID to = UUID.fromString(p.get("to").asText());
        checkTransfer(from, to);
        return bookTransfer(from, to, new BigDecimal(p.get("amount").asText()), p.get("narrative").asText(), maker, checker.id()).ref();
    }

    private void checkTransfer(UUID from, UUID to) {
        if (from == null || to == null) {
            throw ApiException.invalid("required", from == null ? "from_account_id" : "to_account_id");
        }
        if (from.equals(to)) {
            throw ApiException.invalid("same_account", "to_account_id");
        }
        java.util.Set<String> currencies = new java.util.HashSet<>();
        for (UUID id : List.of(from, to)) {
            Map<String, Object> a = one("SELECT a.status, a.currency, p.line FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id", id);
            if ("FIXED_DEPOSIT".equals(a.get("line"))) {
                throw ApiException.invalid("not_for_fixed_deposits", id.equals(from) ? "from_account_id" : "to_account_id");
            }
            currencies.add(((String) a.get("currency")).trim());
        }
        if (currencies.size() > 1) {
            throw ApiException.invalid("use_currency_exchange", "to_account_id");
        }
    }

    /**
     * For close-of-business jobs (standing orders): books the transfer with its charges on the day being closed, or
     * returns why it cannot be booked (nothing is booked then, and nothing is thrown, so the close carries on).
     */
    public String tryTransfer(UUID from, UUID to, BigDecimal amount, String narrative, LocalDate closing) {
        return tryTransfer(from, to, amount, narrative, "TRF", AccountLedger.SYSTEM, null, closing).refused();
    }

    /** Why a transfer was not booked (null if it was), and its entry when it was. */
    public record Tried(String refused, LedgerService.Entry entry) {}

    /** As above, with the transaction code and the people who made and checked it (cheques). */
    public Tried tryTransfer(UUID from, UUID to, BigDecimal amount, String narrative, String code, UUID maker, UUID checker, LocalDate closing) {
        Map<String, Object> a = one("SELECT status, restriction, currency FROM accounts WHERE id = :id", from);
        Map<String, Object> b = one("SELECT status, restriction, currency FROM accounts WHERE id = :id", to);
        if (!a.get("currency").equals(b.get("currency"))) {
            return new Tried("currency_mismatch", null);
        }
        if (!"ACTIVE".equals(a.get("status"))) {
            return new Tried("account_not_active", null);
        }
        if (!"ACTIVE".equals(b.get("status")) && !"DORMANT".equals(b.get("status"))) {
            return new Tried("beneficiary_not_active", null);
        }
        if (List.of("NO_DEBITS", "ALL").contains((String) a.get("restriction")) || List.of("NO_CREDITS", "ALL").contains((String) b.get("restriction"))) {
            return new Tried("account_restricted", null);
        }
        BigDecimal fees = BigDecimal.ZERO;
        for (Map<String, Object> c : charges(from, "TRANSFER_OUT")) {
            fees = fees.add(ProductService.feeIn(rates, ((String) a.get("currency")).trim(), c, amount, closing));
        }
        if (ledger.available(from).compareTo(amount.add(fees)) < 0) {
            return new Tried("insufficient_funds", null);
        }
        return new Tried(null, bookTransfer(from, to, amount, narrative, maker, checker, closing, code));
    }

    private LedgerService.Entry bookTransfer(UUID from, UUID to, BigDecimal amount, String narrative, UUID maker, UUID checker) {
        return bookTransfer(from, to, amount, narrative, maker, checker, null, "TRF");
    }

    private LedgerService.Entry bookTransfer(UUID from, UUID to, BigDecimal amount, String narrative, UUID maker, UUID checker, LocalDate closing,
                                             String code) {
        List<Leg> legs = new ArrayList<>(List.of(Leg.debit(from, amount, narrative + " to " + format(number(to))),
                Leg.credit(to, amount, narrative + " from " + format(number(from)))));
        List<GlLeg> gl = new ArrayList<>();
        String currency = jdbc.queryForObject("SELECT currency FROM accounts WHERE id = :id", Map.of("id", from), String.class).trim();
        for (Map<String, Object> c : charges(from, "TRANSFER_OUT")) {
            BigDecimal fee = ProductService.feeIn(rates, currency, c, amount, closing);
            if (fee.signum() > 0) {
                legs.add(Leg.debit(from, fee, c.get("name") + " (" + c.get("code") + ")"));
                gl.add(new GlLeg((UUID) c.get("income_gl_id"), null, rates.toBase(currency, fee, closing), c.get("name") + " on " + format(number(from))));
            }
        }
        Map<String, Object> branch = one("SELECT branch_id FROM accounts WHERE id = :id", from);
        return ledger.book(new Booking(narrative, code, "TRANSFER", null, (UUID) branch.get("branch_id"), maker, checker, null,
                legs, gl, true, closing));
    }

    /** The active charges of an account's product for an event (TRANSFER_OUT, WITHDRAWAL) or MONTHLY. */
    public List<Map<String, Object>> charges(UUID account, String event) {
        return jdbc.queryForList("""
                SELECT c.* FROM charges c JOIN product_charges pc ON pc.charge_id = c.id JOIN accounts a ON a.product_id = pc.product_id
                WHERE a.id = :a AND c.active AND (c.event = :e OR (:e = 'MONTHLY' AND c.kind = 'MONTHLY')) ORDER BY c.code
                """, new MapSqlParameterSource().addValue("a", account).addValue("e", event));
    }

    // ---- holds, restrictions, dormancy, closure -------------------------------------------------------------

    @Transactional
    public Map<String, Object> hold(UUID account, BigDecimal amount, String reason, LocalDate until, StaffPrincipal by) {
        Map<String, Object> a = one("SELECT status, number FROM accounts WHERE id = :id", account);
        if (!"ACTIVE".equals(a.get("status")) && !"DORMANT".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_active");
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("reason_required", "reason");
        }
        if (until != null && !until.isAfter(days.current().date())) {
            throw ApiException.invalid("invalid", "until_date");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO holds (id, account_id, amount, reason, until_date, created_by) VALUES (:id, :a, :amount, :reason, :until, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("a", account).addValue("amount", Money.positive(amount, "amount"))
                .addValue("reason", reason.trim()).addValue("until", until).addValue("by", by.id()));
        audit.record("account.hold_placed", "account", account, Map.of("hold", id.toString(), "amount", Money.text(amount), "reason", reason.trim()));
        return Map.of("id", id);
    }

    /** Releasing a hold gives money back to the customer: a branch manager approves. */
    @Transactional
    public UUID releaseHold(UUID hold, StaffPrincipal by) {
        Map<String, Object> h = one("SELECT h.*, a.number FROM holds h JOIN accounts a ON a.id = h.account_id WHERE h.id = :id", hold);
        if (!"ACTIVE".equals(h.get("status"))) {
            throw ApiException.conflict("hold_not_active");
        }
        return approvals.create(HOLD_RELEASE_KIND, cut("Release hold of " + Money.text((BigDecimal) h.get("amount")) + " RWF on "
                + format((String) h.get("number")) + ": " + h.get("reason")), Map.of("hold_id", hold.toString(), "account_id",
                h.get("account_id").toString()), by);
    }

    @Transactional
    public String applyHoldRelease(JsonNode p, StaffPrincipal checker) {
        UUID hold = UUID.fromString(p.get("hold_id").asText());
        int n = jdbc.update("UPDATE holds SET status = 'RELEASED', released_at = now(), released_by = :by WHERE id = :id AND status = 'ACTIVE'",
                new MapSqlParameterSource().addValue("id", hold).addValue("by", checker.id()));
        if (n == 0) {
            throw ApiException.conflict("hold_not_active");
        }
        audit.record("account.hold_released", "account", p.get("account_id").asText(), Map.of("hold", hold.toString()));
        return hold.toString();
    }

    /** Releases holds whose end date has come (close of business). */
    public int expireHolds(LocalDate on) {
        return jdbc.update("UPDATE holds SET status = 'RELEASED', released_at = now(), released_by = :by WHERE status = 'ACTIVE' AND until_date <= :d",
                new MapSqlParameterSource().addValue("d", on).addValue("by", AccountLedger.SYSTEM));
    }

    @Transactional
    public UUID restrict(UUID account, String restriction, String reason, StaffPrincipal by) {
        String r = restriction == null ? "" : restriction.trim().toUpperCase(Locale.ROOT);
        if (!List.of("NONE", "NO_DEBITS", "NO_CREDITS", "ALL").contains(r)) {
            throw ApiException.invalid("invalid", "restriction");
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("reason_required", "reason");
        }
        Map<String, Object> a = one("SELECT number, restriction, status FROM accounts WHERE id = :id", account);
        if (r.equals(a.get("restriction"))) {
            throw ApiException.invalid("nothing_changed", "restriction");
        }
        return approvals.create(RESTRICTION_KIND, cut("Posting restriction on " + format((String) a.get("number")) + ": "
                + a.get("restriction") + " -> " + r + " (" + reason.trim() + ")"),
                Map.of("account_id", account.toString(), "restriction", r, "reason", reason.trim()), by);
    }

    @Transactional
    public String applyRestriction(JsonNode p) {
        UUID id = UUID.fromString(p.get("account_id").asText());
        jdbc.update("UPDATE accounts SET restriction = :r, restriction_reason = :reason WHERE id = :id", new MapSqlParameterSource()
                .addValue("id", id).addValue("r", p.get("restriction").asText())
                .addValue("reason", p.get("restriction").asText().equals("NONE") ? null : p.get("reason").asText()));
        audit.record("account.restriction", "account", id, Map.of("restriction", p.get("restriction").asText(), "reason", p.get("reason").asText()));
        return p.get("restriction").asText();
    }

    @Transactional
    public UUID reactivate(UUID account, String reason, StaffPrincipal by) {
        Map<String, Object> a = one("SELECT number, status FROM accounts WHERE id = :id", account);
        if (!"DORMANT".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_dormant");
        }
        return approvals.create(REACTIVATION_KIND, cut("Reactivate dormant account " + format((String) a.get("number"))
                + (reason == null || reason.isBlank() ? "" : ": " + reason.trim())), Map.of("account_id", account.toString()), by);
    }

    @Transactional
    public String applyReactivation(JsonNode p) {
        UUID id = UUID.fromString(p.get("account_id").asText());
        int n = jdbc.update("UPDATE accounts SET status = 'ACTIVE', last_activity_on = :d WHERE id = :id AND status = 'DORMANT'",
                new MapSqlParameterSource().addValue("id", id).addValue("d", days.current().date()));
        if (n == 0) {
            throw ApiException.conflict("account_not_dormant");
        }
        audit.record("account.reactivated", "account", id, Map.of());
        return id.toString();
    }

    /** Closing: interest so far is paid in, the balance goes to another of the customer's accounts, then CLOSED. */
    @Transactional
    public UUID close(UUID account, UUID transferTo, String reason, StaffPrincipal by) {
        Map<String, Object> a = one("SELECT a.number, a.status, a.customer_id, a.balance, p.line FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id", account);
        if (!"ACTIVE".equals(a.get("status")) && !"DORMANT".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_active");
        }
        if ("FIXED_DEPOSIT".equals(a.get("line"))) {
            throw ApiException.conflict("fixed_deposits_close_at_maturity");
        }
        if (((BigDecimal) a.get("balance")).signum() < 0) {
            throw ApiException.conflict("account_overdrawn");
        }
        if (transferTo != null) {
            ownAccount(transferTo, (UUID) a.get("customer_id"), "transfer_to");
            String c1 = jdbc.queryForObject("SELECT currency FROM accounts WHERE id = :id", Map.of("id", account), String.class);
            String c2 = jdbc.queryForObject("SELECT currency FROM accounts WHERE id = :id", Map.of("id", transferTo), String.class);
            if (!c1.equals(c2)) {
                throw ApiException.invalid("use_currency_exchange", "transfer_to");
            }
            if (transferTo.equals(account)) {
                throw ApiException.invalid("same_account", "transfer_to");
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("account_id", account.toString());
        payload.put("transfer_to", transferTo == null ? null : transferTo.toString());
        payload.put("reason", reason == null ? null : reason.trim());
        return approvals.create(CLOSURE_KIND, cut("Close account " + format((String) a.get("number"))
                + (transferTo == null ? "" : ", balance to " + format(number(transferTo)))), payload, by);
    }

    @Transactional
    public String applyClosure(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID id = UUID.fromString(p.get("account_id").asText());
        Map<String, Object> a = oneForUpdate(id);
        Integer held = jdbc.queryForObject("SELECT count(*) FROM holds WHERE account_id = :id AND status = 'ACTIVE'", Map.of("id", id), Integer.class);
        if (held != null && held > 0) {
            throw ApiException.conflict("account_has_holds");
        }
        BigDecimal interest = ((BigDecimal) a.get("accrued_interest")).setScale(2, RoundingMode.DOWN);
        Map<String, Object> p0 = one("SELECT interest_gl_id FROM products WHERE id = :id", (UUID) a.get("product_id"));
        if (interest.signum() > 0 && p0.get("interest_gl_id") != null) {
            String currency = ((String) a.get("currency")).trim();
            BigDecimal wht = tax.on(id, interest);
            BigDecimal grossBase = rates.toBase(currency, interest, null);
            BigDecimal taxBase = grossBase.subtract(rates.toBase(currency, interest.subtract(wht), null));
            List<GlLeg> gls = new ArrayList<>(List.of(new GlLeg((UUID) p0.get("interest_gl_id"), grossBase, null, null)));
            if (taxBase.signum() > 0) {
                gls.add(new GlLeg(tax.gl(), null, taxBase, "Withholding tax"));
            }
            LedgerService.Entry e = ledger.book(new Booking("Interest to closure of " + format((String) a.get("number")), "INT", "INTEREST", null,
                    (UUID) a.get("branch_id"), maker, checker.id(), null, List.of(Leg.credit(id, interest.subtract(wht), null)), gls, false, null));
            tax.record(id, e.id(), e.businessDate(), currency, interest, wht, taxBase);
        }
        BigDecimal balance = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = :id", Map.of("id", id), BigDecimal.class);
        if (balance.signum() > 0) {
            if (p.get("transfer_to").isNull()) {
                throw ApiException.conflict("balance_must_be_moved");
            }
            UUID to = UUID.fromString(p.get("transfer_to").asText());
            ledger.book(new Booking("Closure of " + format((String) a.get("number")), "TRF", "TRANSFER", null, (UUID) a.get("branch_id"),
                    maker, checker.id(), null, List.of(Leg.debit(id, balance, null), Leg.credit(to, balance, null)), List.of(), false, null));
        }
        jdbc.update("UPDATE accounts SET status = 'CLOSED', closed_on = :d, accrued_interest = 0 WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("d", days.current().date()));
        audit.record("account.closed", "account", id, Map.of("number", a.get("number")));
        return (String) a.get("number");
    }

    // ---- reversal ------------------------------------------------------------------------------------------------

    /** A movement on accounts is undone by its mirror image, booked today, once a branch manager approves. */
    @Transactional
    public UUID requestReversal(String ref, String reason, StaffPrincipal by) {
        LedgerService.Entry e = journal.byRef(ref).orElseThrow(ApiException::notFound);
        if (e.reversalOf() != null) {
            throw ApiException.conflict("is_a_reversal");
        }
        if (e.reversedBy() != null) {
            throw ApiException.conflict("already_reversed");
        }
        Integer legs = jdbc.queryForObject("SELECT count(*) FROM account_entries WHERE journal_id = :id", Map.of("id", e.id()), Integer.class);
        if (legs == null || legs == 0) {
            throw ApiException.conflict("not_an_account_movement");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.invalid("reason_required", "reason");
        }
        return approvals.create(REVERSAL_KIND, cut("Reverse " + ref + ": " + e.narrative() + " (" + reason.trim() + ")"),
                Map.of("ref", ref, "reason", reason.trim(), "amount", approvals.entryAmount(ref)), by);
    }

    @Transactional
    public String applyReversal(JsonNode p, UUID maker, StaffPrincipal checker) {
        LedgerService.Entry e = journal.byRef(p.get("ref").asText()).orElseThrow(ApiException::notFound);
        if (e.reversedBy() != null) {
            throw ApiException.conflict("already_reversed");
        }
        List<Leg> legs = jdbc.query("SELECT account_id, debit, credit, narrative FROM account_entries WHERE journal_id = :id ORDER BY id",
                Map.of("id", e.id()), (rs, i) -> new Leg(rs.getObject(1, UUID.class), nz(rs.getBigDecimal(3)), nz(rs.getBigDecimal(2)),
                        "Reversal: " + rs.getString(4)));
        // GL lines that were not account legs (fees, interest, cash): mirrored too
        List<Map<String, Object>> lines = jdbc.queryForList("""
                SELECT l.gl_account_id, l.debit, l.credit, l.narrative FROM journal_lines l WHERE l.entry_id = :id ORDER BY l.id
                """, Map.of("id", e.id()));
        List<GlLeg> gl = new ArrayList<>();
        for (Map<String, Object> l : lines.subList(Math.min(legs.size(), lines.size()), lines.size())) {
            gl.add(new GlLeg((UUID) l.get("gl_account_id"), nz((BigDecimal) l.get("credit")), nz((BigDecimal) l.get("debit")),
                    "Reversal: " + l.get("narrative")));
        }
        Map<String, Object> branch = one("SELECT branch_id FROM accounts WHERE id = :id", legs.get(0).account());
        String narrative = "Reversal of " + e.ref() + ": " + p.get("reason").asText();
        return ledger.book(new Booking(narrative, "REV", "REVERSAL", null, (UUID) branch.get("branch_id"), maker, checker.id(), e.id(),
                legs, gl, false, null)).ref();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null || v.signum() == 0 ? null : v;
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> list(UUID customer, String q) {
        String like = q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase(Locale.ROOT).replace(" ", "") + "%";
        return jdbc.queryForList("""
                SELECT a.id::text AS id, a.number, a.title, a.status, a.balance::text AS balance, a.restriction, a.currency,
                       a.maturity_date, p.code AS product_code, p.name AS product_name, p.line, c.number AS customer_number,
                       c.id::text AS customer_id, c.display_name AS customer_name
                FROM accounts a JOIN products p ON p.id = a.product_id JOIN customers c ON c.id = a.customer_id
                WHERE (CAST(:customer AS uuid) IS NULL OR a.customer_id = :customer)
                  AND (CAST(:like AS text) IS NULL OR a.number LIKE :like OR lower(a.title) LIKE :like OR lower(c.display_name) LIKE :like
                       OR lower(c.number) LIKE :like)
                ORDER BY a.created_at DESC LIMIT 200
                """, new MapSqlParameterSource().addValue("customer", customer).addValue("like", like));
    }

    public Map<String, Object> get(UUID id) {
        Map<String, Object> out = new LinkedHashMap<>(one("""
                SELECT a.id::text AS id, a.number, a.title, a.status, a.currency, a.balance::text AS balance,
                       a.accrued_interest::text AS accrued_interest, coalesce(a.interest_rate, p.interest_rate)::text AS interest_rate,
                       a.restriction, a.restriction_reason, a.opened_on, a.closed_on, a.last_activity_on, a.principal::text AS principal,
                       a.maturity_date, a.maturity_instruction, pa.number AS payout_account, fa.number AS funding_account,
                       p.code AS product_code, p.name AS product_name, p.line, p.min_balance::text AS min_balance,
                       c.id::text AS customer_id, c.number AS customer_number, c.display_name AS customer_name, b.code AS branch_code,
                       a.overdraft_limit::text AS overdraft_limit, a.overdraft_rate::text AS overdraft_rate, a.overdraft_expiry, a.excess_since,
                       round(a.accrued_debit_interest, 2)::text AS accrued_debit_interest
                FROM accounts a JOIN products p ON p.id = a.product_id JOIN customers c ON c.id = a.customer_id JOIN branches b ON b.id = a.branch_id
                LEFT JOIN accounts pa ON pa.id = a.payout_account_id LEFT JOIN accounts fa ON fa.id = a.funding_account_id
                WHERE a.id = :id
                """, id));
        out.put("available", ledger.available(id).max(BigDecimal.ZERO).toPlainString());
        out.put("holds", jdbc.queryForList("""
                SELECT h.id::text AS id, h.amount::text AS amount, h.reason, h.until_date, h.status, h.created_at, s.full_name AS placed_by
                FROM holds h JOIN staff s ON s.id = h.created_by WHERE h.account_id = :id ORDER BY h.created_at DESC
                """, Map.of("id", id)));
        return out;
    }

    /** Opening balance, every movement with its running balance, and the closing balance, between two dates. */
    public Map<String, Object> statement(UUID id, LocalDate from, LocalDate to) {
        LocalDate f = from == null ? days.current().date().minusDays(30) : from;
        LocalDate t = to == null ? days.current().date() : to;
        if (t.isBefore(f)) {
            throw ApiException.invalid("invalid", "to");
        }
        BigDecimal opening = jdbc.query("""
                SELECT balance_after FROM account_entries WHERE account_id = :a AND business_date < :f ORDER BY id DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("a", id).addValue("f", f), (rs, i) -> rs.getBigDecimal(1))
                .stream().findFirst().orElse(BigDecimal.ZERO.setScale(2));
        List<Map<String, Object>> entries = jdbc.queryForList("""
                SELECT e.business_date, e.value_date, e.code, t.name AS code_name, e.narrative, e.debit::text AS debit, e.credit::text AS credit,
                       e.balance_after::text AS balance_after, j.ref
                FROM account_entries e JOIN transaction_codes t ON t.code = e.code JOIN journal_entries j ON j.id = e.journal_id
                WHERE e.account_id = :a AND e.business_date BETWEEN :f AND :t ORDER BY e.id
                """, new MapSqlParameterSource().addValue("a", id).addValue("f", f).addValue("t", t));
        Map<String, Object> out = new LinkedHashMap<>(get(id));
        out.put("from", f);
        out.put("to", t);
        out.put("opening_balance", opening.toPlainString());
        out.put("entries", entries);
        out.put("closing_balance", entries.isEmpty() ? opening.toPlainString() : entries.get(entries.size() - 1).get("balance_after"));
        return out;
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private UUID ownAccount(UUID account, UUID customer, String field) {
        if (account == null) {
            throw ApiException.invalid("required", field);
        }
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT a.customer_id, a.status, a.currency, p.line FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id", Map.of("id", account));
        if (found.isEmpty() || !customer.equals(found.get(0).get("customer_id"))) {
            throw ApiException.invalid("not_customers_account", field);
        }
        if (!"ACTIVE".equals(found.get(0).get("status")) || "FIXED_DEPOSIT".equals(found.get(0).get("line"))) {
            throw ApiException.invalid("account_not_active", field);
        }
        return account;
    }

    private UUID byNumber(String number) {
        if (number == null || number.isBlank()) {
            throw ApiException.invalid("required", "to_account_number");
        }
        return jdbc.query("SELECT id FROM accounts WHERE number = :n", Map.of("n", number.replaceAll("\\D", "")),
                (rs, i) -> rs.getObject(1, UUID.class)).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown_account_number", "to_account_number"));
    }

    String number(UUID account) {
        return jdbc.queryForObject("SELECT number FROM accounts WHERE id = :id", Map.of("id", account), String.class);
    }

    /** 12 digits: 11 from a sequence, then a Luhn check digit (a mistyped number is caught). */
    private String number() {
        Long seq = jdbc.queryForObject("SELECT nextval('account_number_seq')", Map.of(), Long.class);
        String body = String.format("%011d", seq);
        return body + luhn(body);
    }

    static int luhn(String digits) {
        int sum = 0;
        boolean twice = true;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            twice = !twice;
        }
        return (10 - sum % 10) % 10;
    }

    public static boolean validNumber(String number) {
        return number != null && number.matches("\\d{12}") && luhn(number.substring(0, 11)) == number.charAt(11) - '0';
    }

    static String format(String n) {
        return n == null || n.length() != 12 ? n : n.substring(0, 4) + " " + n.substring(4, 8) + " " + n.substring(8);
    }

    private Map<String, Object> one(String sql, UUID id) {
        List<Map<String, Object>> found = jdbc.queryForList(sql, Map.of("id", id));
        if (found.isEmpty()) {
            throw ApiException.notFound();
        }
        return found.get(0);
    }

    private Map<String, Object> oneForUpdate(UUID id) {
        return one("SELECT * FROM accounts WHERE id = :id FOR UPDATE", id);
    }

    private static String cut(String s) {
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
