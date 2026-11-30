package rw.corebanking.cheque;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.account.AccountService;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.security.StaffPrincipal;

/**
 * Cheques on current accounts. Customer service issues a book (25, 50 or 100 leaves, numbered from the bank's
 * sequence). The customer can stop a cheque (at once); lifting a stop needs a branch manager. A cheque presented here
 * is paid into the payee's account at this bank, with the transfer charges: up to the bank's transfer limit at once,
 * above it after a branch manager approves. A cheque that cannot be paid (funds, restriction) is returned unpaid with
 * the reason, and stays on the record of returned cheques.
 */
@Service
public class ChequeService {

    public static final String PAY_KIND = "CHEQUE_PAYMENT";
    public static final String LIFT_KIND = "CHEQUE_STOP_LIFT";

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountService accounts;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;

    public ChequeService(NamedParameterJdbcTemplate jdbc, AccountService accounts, ApprovalService approvals, BusinessDateService days,
                         AuditService audit) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    @Transactional
    public Map<String, Object> issueBook(UUID account, Integer leaves, StaffPrincipal by) {
        int n = leaves == null ? 25 : leaves;
        if (n != 25 && n != 50 && n != 100) {
            throw ApiException.invalid("invalid", "leaves");
        }
        Map<String, Object> a = jdbc.queryForList("""
                SELECT a.status, a.currency, p.line FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id
                """, Map.of("id", account)).stream().findFirst().orElseThrow(ApiException::notFound);
        if (!"CURRENT".equals(a.get("line"))) {
            throw ApiException.conflict("cheques_on_current_accounts");
        }
        if (!"ACTIVE".equals(a.get("status"))) {
            throw ApiException.conflict("account_not_active");
        }
        // One book at a time (a transaction lock), so its leaves are consecutive numbers from the sequence.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(724301)::text", Map.of(), String.class);
        Long first = jdbc.queryForList("SELECT nextval('cheque_number_seq') FROM generate_series(1, :n)", Map.of("n", n), Long.class)
                .stream().min(Long::compare).orElseThrow();
        UUID book = UUID.randomUUID();
        int from = first.intValue();
        int to = from + n - 1;
        jdbc.update("""
                INSERT INTO cheque_books (id, account_id, first_number, last_number, issued_on, issued_by) VALUES (:id, :a, :f, :l, :d, :by)
                """, new MapSqlParameterSource().addValue("id", book).addValue("a", account).addValue("f", from).addValue("l", to)
                .addValue("d", days.current().date()).addValue("by", by.id()));
        jdbc.update("""
                INSERT INTO cheques (account_id, number, book_id) SELECT :a, g, :b FROM generate_series(CAST(:f AS integer), CAST(:l AS integer)) g
                """, new MapSqlParameterSource().addValue("a", account).addValue("b", book).addValue("f", from).addValue("l", to));
        audit.record("cheque_book.issued", "account", account, Map.of("first", from, "last", to));
        return Map.of("id", book, "first_number", from, "last_number", to);
    }

    public Map<String, Object> forAccount(UUID account) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("books", jdbc.queryForList("""
                SELECT b.id, b.first_number, b.last_number, b.issued_on,
                       (SELECT count(*) FROM cheques c WHERE c.book_id = b.id AND c.status = 'UNUSED') AS unused
                FROM cheque_books b WHERE b.account_id = :a ORDER BY b.first_number DESC
                """, Map.of("a", account)));
        out.put("cheques", jdbc.queryForList("""
                SELECT c.number, c.status, c.amount, c.presented_on, c.reason, p.number AS payee_account, j.ref
                FROM cheques c LEFT JOIN accounts p ON p.id = c.payee_account LEFT JOIN journal_entries j ON j.id = c.journal_id
                WHERE c.account_id = :a AND c.status <> 'UNUSED' ORDER BY c.updated_at DESC NULLS LAST, c.number DESC LIMIT 200
                """, Map.of("a", account)));
        return out;
    }

    // ---- stops ---------------------------------------------------------------------------------------------------

    @Transactional
    public Map<String, Object> stop(UUID account, Integer from, Integer to, String reason, StaffPrincipal by) {
        if (from == null) {
            throw ApiException.invalid("required", "from_number");
        }
        int last = to == null ? from : to;
        if (last < from || last - from > 100) {
            throw ApiException.invalid("invalid", "to_number");
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("required", "reason");
        }
        int n = jdbc.update("""
                UPDATE cheques SET status = 'STOPPED', reason = :r, updated_by = :by, updated_at = now()
                WHERE account_id = :a AND number BETWEEN :f AND :l AND status = 'UNUSED'
                """, new MapSqlParameterSource().addValue("r", reason.trim()).addValue("by", by.id()).addValue("a", account)
                .addValue("f", from).addValue("l", last));
        if (n == 0) {
            throw ApiException.conflict("no_unused_cheques");
        }
        audit.record("cheque.stopped", "account", account, Map.of("from", from, "to", last, "reason", reason.trim()));
        return Map.of("stopped", n);
    }

    @Transactional
    public UUID requestLift(UUID account, Integer number, String reason, StaffPrincipal by) {
        Map<String, Object> c = cheque(account, number);
        if (!"STOPPED".equals(c.get("status"))) {
            throw ApiException.conflict("cheque_not_stopped");
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("required", "reason");
        }
        return approvals.create(LIFT_KIND, "Lift the stop on cheque " + number + " of account " + c.get("account_number") + ": " + reason.trim(),
                Map.of("account_id", account.toString(), "number", number), by);
    }

    @Transactional
    public String approveLift(JsonNode p, StaffPrincipal checker) {
        UUID account = UUID.fromString(p.get("account_id").asText());
        int number = p.get("number").asInt();
        int n = jdbc.update("""
                UPDATE cheques SET status = 'UNUSED', reason = NULL, updated_by = :by, updated_at = now()
                WHERE account_id = :a AND number = :n AND status = 'STOPPED'
                """, new MapSqlParameterSource().addValue("by", checker.id()).addValue("a", account).addValue("n", number));
        if (n == 0) {
            throw ApiException.conflict("cheque_not_stopped");
        }
        audit.record("cheque.stop_lifted", "account", account, Map.of("number", number));
        return String.valueOf(number);
    }

    // ---- presenting ----------------------------------------------------------------------------------------------

    public record PresentIn(String drawerAccountNumber, Integer chequeNumber, BigDecimal amount, UUID payeeAccountId, String payeeAccountNumber,
                            String narrative) {}

    @Transactional
    public Map<String, Object> present(PresentIn in, StaffPrincipal by) {
        UUID drawer = byNumber(in.drawerAccountNumber(), "drawer_account_number");
        UUID payee = in.payeeAccountId() != null ? in.payeeAccountId() : byNumber(in.payeeAccountNumber(), "payee_account_number");
        if (drawer.equals(payee)) {
            throw ApiException.invalid("same_account", "payee_account_number");
        }
        BigDecimal amount = Money.positive(in.amount(), "amount");
        Map<String, Object> c = cheque(drawer, in.chequeNumber());
        String status = (String) c.get("status");
        if (!"UNUSED".equals(status)) {
            throw ApiException.conflict(switch (status) {
                case "STOPPED" -> "cheque_stopped";
                case "PAID" -> "cheque_already_paid";
                case "PRESENTED" -> "cheque_waiting_approval";
                default -> "cheque_returned_before";
            });
        }
        String narrative = in.narrative() == null || in.narrative().isBlank() ? "Cheque " + in.chequeNumber() : in.narrative().trim() + " (cheque " + in.chequeNumber() + ")";
        LocalDate today = days.current().date();
        BigDecimal limit = jdbc.queryForObject("SELECT transfer_authorise_above FROM bank_limits", Map.of(), BigDecimal.class);
        Map<String, Object> out = new LinkedHashMap<>();
        if (amount.compareTo(limit) > 0) {
            mark(drawer, in.chequeNumber(), "PRESENTED", amount, payee, null, today, null, by.id());
            out.put("approval_id", approvals.create(PAY_KIND, "Pay cheque " + in.chequeNumber() + " of " + Money.text(amount) + " RWF from "
                    + c.get("account_number") + " into " + number(payee), Map.of("drawer", drawer.toString(), "number", in.chequeNumber(),
                    "amount", amount.toPlainString(), "payee", payee.toString(), "narrative", narrative), by));
            return out;
        }
        return pay(drawer, in.chequeNumber(), amount, payee, narrative, by.id(), null);
    }

    private Map<String, Object> pay(UUID drawer, int number, BigDecimal amount, UUID payee, String narrative, UUID maker, UUID checker) {
        LocalDate today = days.current().date();
        AccountService.Tried t = accounts.tryTransfer(drawer, payee, amount, narrative, "CHQ", maker, checker, null);
        Map<String, Object> out = new LinkedHashMap<>();
        if (t.refused() != null) {
            mark(drawer, number, "RETURNED", amount, payee, null, today, t.refused(), maker);
            audit.record("cheque.returned", "account", drawer, Map.of("number", number, "reason", t.refused()));
            out.put("returned", true);
            out.put("reason", t.refused());
            return out;
        }
        mark(drawer, number, "PAID", amount, payee, t.entry().id(), today, null, maker);
        out.put("ref", t.entry().ref());
        return out;
    }

    @Transactional
    public String approvePayment(JsonNode p, UUID maker, StaffPrincipal checker) {
        UUID drawer = UUID.fromString(p.get("drawer").asText());
        int number = p.get("number").asInt();
        Map<String, Object> c = cheque(drawer, number);
        if (!"PRESENTED".equals(c.get("status"))) {
            throw ApiException.conflict("cheque_not_presented");
        }
        Map<String, Object> r = pay(drawer, number, new BigDecimal(p.get("amount").asText()), UUID.fromString(p.get("payee").asText()),
                p.get("narrative").asText(), maker, checker.id());
        return r.containsKey("ref") ? (String) r.get("ref") : "returned: " + r.get("reason");
    }

    public void paymentRejected(JsonNode p, String reason) {
        mark(UUID.fromString(p.get("drawer").asText()), p.get("number").asInt(), "RETURNED", new BigDecimal(p.get("amount").asText()),
                UUID.fromString(p.get("payee").asText()), null, days.current().date(), reason == null ? "not_authorised" : "not_authorised: " + reason, null);
    }

    /** Cheques returned unpaid between two days (for follow-up and the credit bureau). */
    public List<Map<String, Object>> returned(LocalDate from, LocalDate to) {
        return jdbc.queryForList("""
                SELECT c.number, c.amount, c.presented_on, c.reason, a.number AS account_number, cu.number AS customer_number, cu.display_name AS customer,
                       p.number AS payee_account
                FROM cheques c JOIN accounts a ON a.id = c.account_id JOIN customers cu ON cu.id = a.customer_id LEFT JOIN accounts p ON p.id = c.payee_account
                WHERE c.status = 'RETURNED' AND c.presented_on BETWEEN :f AND :t ORDER BY c.presented_on DESC, c.number
                """, new MapSqlParameterSource().addValue("f", from).addValue("t", to));
    }

    private void mark(UUID account, int number, String status, BigDecimal amount, UUID payee, Long journal, LocalDate on, String reason, UUID by) {
        jdbc.update("""
                UPDATE cheques SET status = :s, amount = :amt, payee_account = :p, journal_id = :j, presented_on = :d, reason = :r,
                    updated_by = :by, updated_at = now() WHERE account_id = :a AND number = :n
                """, new MapSqlParameterSource().addValue("s", status).addValue("amt", amount).addValue("p", payee).addValue("j", journal)
                .addValue("d", on).addValue("r", reason == null ? null : reason.length() > 200 ? reason.substring(0, 200) : reason)
                .addValue("by", by).addValue("a", account).addValue("n", number));
    }

    private Map<String, Object> cheque(UUID account, Integer number) {
        if (number == null) {
            throw ApiException.invalid("required", "cheque_number");
        }
        return jdbc.queryForList("""
                SELECT c.*, a.number AS account_number FROM cheques c JOIN accounts a ON a.id = c.account_id
                WHERE c.account_id = :a AND c.number = :n FOR UPDATE OF c
                """, new MapSqlParameterSource().addValue("a", account).addValue("n", number)).stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("unknown_cheque", "cheque_number"));
    }

    private UUID byNumber(String number, String field) {
        String n = number == null ? "" : number.replaceAll("\\D", "");
        return jdbc.query("SELECT id FROM accounts WHERE number = :n", Map.of("n", n), (rs, i) -> rs.getObject(1, UUID.class)).stream()
                .findFirst().orElseThrow(() -> ApiException.invalid("unknown_account_number", field));
    }

    private String number(UUID account) {
        return jdbc.queryForObject("SELECT number FROM accounts WHERE id = :id", Map.of("id", account), String.class);
    }
}
