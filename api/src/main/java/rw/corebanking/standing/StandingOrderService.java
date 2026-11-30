package rw.corebanking.standing;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * Standing orders. Customer service records the customer's instruction (from one of their accounts to any account in
 * the bank, a fixed amount, weekly to yearly, from a start date, optionally to an end date); a branch manager approves.
 * At each close of business, orders due on or before the day being closed are paid as transfers, with the transfer
 * charges (an order due on a weekend or holiday is paid at the next close). If funds are short it is tried again at each
 * close for {@value #RETRY_DAYS} days, then skipped to its next date. Every attempt is kept.
 * Customer service can cancel an order at once.
 */
@Service
public class StandingOrderService {

    public static final String KIND = "STANDING_ORDER";
    static final int RETRY_DAYS = 3;

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountService accounts;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;

    public StandingOrderService(NamedParameterJdbcTemplate jdbc, AccountService accounts, ApprovalService approvals, BusinessDateService days,
                                AuditService audit) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    public record OrderIn(UUID fromAccountId, UUID toAccountId, String toAccountNumber, BigDecimal amount, String frequency,
                          LocalDate startDate, LocalDate endDate, String narrative) {}

    @Transactional
    public Map<String, Object> create(OrderIn in, StaffPrincipal maker) {
        if (in.fromAccountId() == null) {
            throw ApiException.invalid("required", "from_account_id");
        }
        UUID to = in.toAccountId();
        if (to == null) {
            String n = in.toAccountNumber() == null ? "" : in.toAccountNumber().replaceAll("\\D", "");
            to = jdbc.query("SELECT id FROM accounts WHERE number = :n", Map.of("n", n), (rs, i) -> rs.getObject(1, UUID.class)).stream()
                    .findFirst().orElseThrow(() -> ApiException.invalid("unknown_account_number", "to_account_number"));
        }
        if (to.equals(in.fromAccountId())) {
            throw ApiException.invalid("same_account", "to_account_id");
        }
        Map<String, Object> from = account(in.fromAccountId(), "from_account_id");
        Map<String, Object> dest = account(to, "to_account_id");
        if (!"ACTIVE".equals(from.get("status"))) {
            throw ApiException.invalid("account_not_active", "from_account_id");
        }
        for (Map<String, Object> a : List.of(from, dest)) {
            if ("FIXED_DEPOSIT".equals(a.get("line"))) {
                throw ApiException.invalid("not_for_fixed_deposits", a == from ? "from_account_id" : "to_account_id");
            }
        }
        BigDecimal amount = Money.positive(in.amount(), "amount");
        String frequency = in.frequency() == null ? "" : in.frequency().trim().toUpperCase(Locale.ROOT);
        if (!List.of("WEEKLY", "MONTHLY", "QUARTERLY", "YEARLY").contains(frequency)) {
            throw ApiException.invalid("invalid", "frequency");
        }
        LocalDate today = days.current().date();
        LocalDate start = in.startDate() == null ? today : in.startDate();
        if (start.isBefore(today)) {
            throw ApiException.invalid("not_in_the_past", "start_date");
        }
        if (in.endDate() != null && in.endDate().isBefore(start)) {
            throw ApiException.invalid("before_start", "end_date");
        }
        String narrative = in.narrative() == null || in.narrative().isBlank() ? "Standing order" : in.narrative().trim();
        if (narrative.length() > 140) {
            throw ApiException.invalid("too_long", "narrative");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO standing_orders (id, from_account, to_account, amount, frequency, start_date, end_date, next_date, narrative, status, created_by)
                VALUES (:id, :from, :to, :amount, :f, :start, :end, :start, :n, 'PENDING', :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("from", in.fromAccountId()).addValue("to", to)
                .addValue("amount", amount).addValue("f", frequency).addValue("start", start).addValue("end", in.endDate())
                .addValue("n", narrative).addValue("by", maker.id()));
        String summary = "Standing order: " + Money.text(amount) + " RWF " + frequency.toLowerCase(Locale.ROOT) + " from " + from.get("number")
                + " (" + from.get("customer") + ") to " + dest.get("number") + " (" + dest.get("customer") + "), from " + start
                + (in.endDate() == null ? "" : " to " + in.endDate()) + ": " + narrative;
        UUID approval = approvals.create(KIND, summary.length() > 300 ? summary.substring(0, 300) : summary,
                Map.of("order_id", id.toString()), maker);
        audit.record("standing_order.created", "standing_order", id, Map.of("amount", Money.text(amount), "frequency", frequency));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("approval_id", approval);
        return out;
    }

    @Transactional
    public String approve(JsonNode p, StaffPrincipal checker) {
        UUID id = UUID.fromString(p.get("order_id").asText());
        int n = jdbc.update("UPDATE standing_orders SET status = 'ACTIVE', approved_by = :by WHERE id = :id AND status = 'PENDING'",
                Map.of("by", checker.id(), "id", id));
        if (n == 0) {
            throw ApiException.conflict("order_not_pending");
        }
        audit.record("standing_order.approved", "standing_order", id, Map.of());
        return id.toString();
    }

    public void rejected(JsonNode p) {
        jdbc.update("UPDATE standing_orders SET status = 'REJECTED' WHERE id = :id AND status = 'PENDING'",
                Map.of("id", UUID.fromString(p.get("order_id").asText())));
    }

    @Transactional
    public void cancel(UUID id, StaffPrincipal by) {
        int n = jdbc.update("UPDATE standing_orders SET status = 'CANCELLED', cancelled_by = :by WHERE id = :id AND status = 'ACTIVE'",
                Map.of("by", by.id(), "id", id));
        if (n == 0) {
            throw ApiException.conflict("order_not_active");
        }
        audit.record("standing_order.cancelled", "standing_order", id, Map.of());
    }

    public List<Map<String, Object>> list(UUID account, String status) {
        return jdbc.queryForList("""
                SELECT o.id, o.amount, o.frequency, o.start_date, o.end_date, o.next_date, o.narrative, o.status, o.failed_since, o.runs,
                       f.id AS from_id, f.number AS from_number, t.id AS to_id, t.number AS to_number, cf.display_name AS customer,
                       ct.display_name AS beneficiary,
                       (SELECT r.outcome FROM standing_order_runs r WHERE r.order_id = o.id ORDER BY r.id DESC LIMIT 1) AS last_outcome
                FROM standing_orders o JOIN accounts f ON f.id = o.from_account JOIN accounts t ON t.id = o.to_account
                JOIN customers cf ON cf.id = f.customer_id JOIN customers ct ON ct.id = t.customer_id
                WHERE (CAST(:a AS uuid) IS NULL OR o.from_account = :a OR o.to_account = :a) AND (CAST(:s AS text) IS NULL OR o.status = :s)
                ORDER BY o.next_date, o.created_at LIMIT 500
                """, new MapSqlParameterSource().addValue("a", account).addValue("s", status == null || status.isBlank() ? null : status));
    }

    public List<Map<String, Object>> runs(UUID id) {
        return jdbc.queryForList("SELECT due_date, run_on, outcome FROM standing_order_runs WHERE order_id = :id ORDER BY id DESC LIMIT 100",
                Map.of("id", id));
    }

    // ---- close of business ---------------------------------------------------------------------------------------

    /** Pays every active order due on or before {@code day}; returns {paid, failed}. */
    int[] run(LocalDate day, LocalDate closing) {
        List<Map<String, Object>> due = jdbc.queryForList("""
                SELECT * FROM standing_orders WHERE status = 'ACTIVE' AND next_date <= :d ORDER BY next_date, created_at
                """, Map.of("d", day));
        int paid = 0;
        int failed = 0;
        for (Map<String, Object> o : due) {
            UUID id = (UUID) o.get("id");
            LocalDate dueDate = ((java.sql.Date) o.get("next_date")).toLocalDate();
            String outcome = accounts.tryTransfer((UUID) o.get("from_account"), (UUID) o.get("to_account"), (BigDecimal) o.get("amount"),
                    (String) o.get("narrative") + " (standing order)", closing);
            jdbc.update("INSERT INTO standing_order_runs (order_id, due_date, run_on, outcome) VALUES (:o, :due, :d, :out)",
                    new MapSqlParameterSource().addValue("o", id).addValue("due", dueDate).addValue("d", day)
                            .addValue("out", outcome == null ? "PAID" : outcome));
            boolean giveUp = outcome != null && !day.isBefore(dueDate.plusDays(RETRY_DAYS));
            if (outcome == null || giveUp) {
                LocalDate next = next(((java.sql.Date) o.get("start_date")).toLocalDate(), dueDate, (String) o.get("frequency"));
                LocalDate end = o.get("end_date") == null ? null : ((java.sql.Date) o.get("end_date")).toLocalDate();
                boolean ended = end != null && next.isAfter(end);
                jdbc.update("""
                        UPDATE standing_orders SET next_date = :n, failed_since = NULL, runs = runs + :paid,
                            status = CASE WHEN :ended THEN 'ENDED' ELSE status END WHERE id = :id
                        """, new MapSqlParameterSource().addValue("n", next).addValue("paid", outcome == null ? 1 : 0)
                        .addValue("ended", ended).addValue("id", id));
            } else {
                jdbc.update("UPDATE standing_orders SET failed_since = :d WHERE id = :id AND failed_since IS NULL",
                        new MapSqlParameterSource().addValue("d", dueDate).addValue("id", id));
            }
            if (outcome == null) {
                paid++;
            } else {
                failed++;
            }
        }
        return new int[] {paid, failed};
    }

    /** The first scheduled date after {@code due}, counted from the start so the day of the month is kept (31st, 30th, 31st...). */
    public static LocalDate next(LocalDate start, LocalDate due, String frequency) {
        for (int k = 1; ; k++) {
            LocalDate d = switch (frequency) {
                case "WEEKLY" -> start.plusWeeks(k);
                case "QUARTERLY" -> start.plusMonths(3L * k);
                case "YEARLY" -> start.plusYears(k);
                default -> start.plusMonths(k);
            };
            if (d.isAfter(due)) {
                return d;
            }
        }
    }

    private Map<String, Object> account(UUID id, String field) {
        return jdbc.queryForList("""
                SELECT a.id, a.number, a.status, p.line, c.display_name AS customer FROM accounts a JOIN products p ON p.id = a.product_id
                JOIN customers c ON c.id = a.customer_id WHERE a.id = :id
                """, Map.of("id", id)).stream().findFirst().orElseThrow(() -> ApiException.invalid("unknown_account", field));
    }
}
