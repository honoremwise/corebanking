package rw.corebanking.ledger;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.gl.GlAccount;
import rw.corebanking.gl.GlAccounts;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.StaffPrincipal;

/**
 * Journal entries. A manual journal or a reversal is requested by one finance officer and posted only when another
 * approves it (maker-checker).
 */
@RestController
@RequestMapping("/api/journal")
public class JournalController {

    private static final int PAGE = 50;
    private final LedgerService ledger;
    private final GlAccounts accounts;
    private final ApprovalService approvals;
    private final NamedParameterJdbcTemplate jdbc;

    public JournalController(LedgerService ledger, GlAccounts accounts, ApprovalService approvals,
                             NamedParameterJdbcTemplate jdbc) {
        this.ledger = ledger;
        this.accounts = accounts;
        this.approvals = approvals;
        this.jdbc = jdbc;
    }

    public record LineIn(@NotBlank String glCode, BigDecimal debit, BigDecimal credit, @Size(max = 300) String narrative) {}

    public record ManualIn(@NotBlank @Size(max = 300) String narrative, LocalDate valueDate,
                           @NotNull @Size(min = 2, max = 500) List<@Valid LineIn> lines) {}

    public record ReverseIn(@NotBlank @Size(max = 200) String reason) {}

    public record Row(String ref, LocalDate businessDate, LocalDate valueDate, OffsetDateTime postedAt, String narrative,
                      String source, String maker, String checker, BigDecimal total, boolean reversed) {}

    @GetMapping
    @PreAuthorize("hasAuthority('journal.view')")
    public Map<String, Object> list(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
                                    @RequestParam(required = false) String q, @RequestParam(defaultValue = "1") int page) {
        int p = Math.max(page, 1);
        List<Row> rows = jdbc.query("""
                SELECT e.ref, e.business_date, e.value_date, e.posted_at, e.narrative, e.source, m.full_name AS maker,
                       c.full_name AS checker, (SELECT sum(debit) FROM journal_lines l WHERE l.entry_id = e.id) AS total,
                       EXISTS (SELECT 1 FROM journal_entries r WHERE r.reversal_of = e.id) AS reversed
                FROM journal_entries e JOIN staff m ON m.id = e.maker_id LEFT JOIN staff c ON c.id = e.checker_id
                WHERE (CAST(:from AS date) IS NULL OR e.business_date >= :from)
                  AND (CAST(:to AS date) IS NULL OR e.business_date <= :to)
                  AND (CAST(:q AS text) IS NULL OR e.ref ILIKE :like OR e.narrative ILIKE :like)
                ORDER BY e.id DESC LIMIT :limit OFFSET :offset
                """, new MapSqlParameterSource().addValue("from", from).addValue("to", to)
                .addValue("q", q == null || q.isBlank() ? null : q.trim())
                .addValue("like", q == null ? null : "%" + q.trim().replace("%", "\\%").replace("_", "\\_") + "%")
                .addValue("limit", PAGE + 1).addValue("offset", (p - 1) * PAGE),
                (rs, i) -> new Row(rs.getString("ref"), rs.getObject("business_date", LocalDate.class),
                        rs.getObject("value_date", LocalDate.class), rs.getObject("posted_at", OffsetDateTime.class),
                        rs.getString("narrative"), rs.getString("source"), rs.getString("maker"), rs.getString("checker"),
                        rs.getBigDecimal("total"), rs.getBoolean("reversed")));
        boolean more = rows.size() > PAGE;
        return Map.of("items", more ? rows.subList(0, PAGE) : rows, "page", p, "more", more);
    }

    @GetMapping("/{ref}")
    @PreAuthorize("hasAuthority('journal.view')")
    public LedgerService.Entry get(@PathVariable String ref) {
        return ledger.byRef(ref).orElseThrow(ApiException::notFound);
    }

    /** A manual journal, checked now and posted when another finance officer approves it. */
    @PostMapping("/requests")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('journal.post')")
    public Map<String, Object> request(@Valid @RequestBody ManualIn data) {
        StaffPrincipal me = CurrentStaff.get();
        List<LedgerService.Line> lines = new ArrayList<>();
        List<Map<String, Object>> stored = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < data.lines().size(); i++) {
            LineIn in = data.lines().get(i);
            String codeField = "lines." + i + ".gl_code";
            GlAccount account = accounts.byCode(in.glCode().trim())
                    .orElseThrow(() -> ApiException.invalid("unknown_account", codeField));
            lines.add(new LedgerService.Line(account.id(), in.debit(), in.credit(), blank(in.narrative())));
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("gl_code", account.code());
            s.put("debit", in.debit() == null ? null : Money.text(Money.positive(in.debit(), "lines." + i + ".debit")));
            s.put("credit", in.credit() == null ? null : Money.text(Money.positive(in.credit(), "lines." + i + ".credit")));
            s.put("narrative", blank(in.narrative()));
            stored.add(s);
            if (in.debit() != null) {
                total = total.add(in.debit());
            }
        }
        ledger.check(new LedgerService.Posting(data.narrative(), "MANUAL", data.valueDate(), me.branchId(), me.id(), null, null, lines));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("narrative", data.narrative().trim());
        payload.put("value_date", data.valueDate() == null ? null : data.valueDate().toString());
        payload.put("branch_id", me.branchId() == null ? null : me.branchId().toString());
        payload.put("lines", stored);
        payload.put("amount", total.toPlainString());
        String summary = "Manual journal: " + data.narrative().trim() + " (" + Money.text(total) + ")";
        UUID id = approvals.create("MANUAL_JOURNAL", summary.length() > 300 ? summary.substring(0, 300) : summary, payload, me);
        return Map.of("approval_id", id);
    }

    /** A reversal, posted when another finance officer approves it. */
    @PostMapping("/{ref}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('journal.reverse')")
    public Map<String, Object> reverse(@PathVariable String ref, @Valid @RequestBody ReverseIn data) {
        LedgerService.Entry original = ledger.checkReversible(ref);
        UUID id = approvals.create("REVERSAL", "Reverse " + original.ref() + ": " + data.reason().trim(),
                Map.of("ref", original.ref(), "reason", data.reason().trim(), "amount", approvals.entryAmount(original.ref())), CurrentStaff.get());
        return Map.of("approval_id", id);
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
